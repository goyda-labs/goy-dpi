// VM experiment. Temporarily overrides the route to one Telegram test address.
#define WIN32_LEAN_AND_MEAN
#include <winsock2.h>
#include <ws2tcpip.h>
#include <windows.h>
#include <iphlpapi.h>
#include <stdexcept>
#include <string>
#pragma comment(lib, "iphlpapi.lib")
#pragma comment(lib, "ws2_32.lib")
#pragma comment(lib, "user32.lib")

namespace {
struct Handle {
    HANDLE value = nullptr;
    ~Handle() { if (value) CloseHandle(value); }
};

void Verify(DWORD code, const char* operation) {
    if (code != NO_ERROR) throw std::runtime_error(std::string(operation) + ": " + std::to_string(code));
}

struct Route {
    MIB_IPFORWARD_ROW2 row{};
    bool added = false;
    Route(NET_LUID luid, SOCKADDR_INET destination, SOCKADDR_INET nextHop, ULONG metric) {
        InitializeIpForwardEntry(&row);
        row.InterfaceLuid = luid;
        row.DestinationPrefix.Prefix = destination;
        row.DestinationPrefix.PrefixLength = 32;
        row.NextHop = nextHop;
        row.Metric = metric;
        row.Protocol = MIB_IPPROTO_NETMGMT;
        row.ValidLifetime = row.PreferredLifetime = 90;
        Verify(CreateIpForwardEntry2(&row), "Create temporary host route");
        added = true;
    }
    DWORD Remove() {
        if (!added) return 0;
        DWORD error = DeleteIpForwardEntry2(&row);
        if (!error || error == ERROR_NOT_FOUND) added = false;
        return added ? error : 0;
    }
    ~Route() { Remove(); }
};

std::wstring Address(IN_ADDR address) {
    wchar_t text[INET_ADDRSTRLEN]{};
    return InetNtopW(AF_INET, &address, text, ARRAYSIZE(text)) ? text : L"?";
}

std::wstring CheckApps() {
    wchar_t executable[MAX_PATH]{};
    DWORD size = GetModuleFileNameW(nullptr, executable, ARRAYSIZE(executable));
    if (!size || size >= ARRAYSIZE(executable)) throw std::runtime_error("Find test directory");
    auto directory = std::wstring(executable, size);
    directory.erase(directory.find_last_of(L'\\'));
    auto checker = directory + L"\\SplitVmCheck.exe";
    auto command = L"\"" + checker + L"\" --inverse";
    Handle reader, writer, input;
    SECURITY_ATTRIBUTES inherit{sizeof(inherit), nullptr, TRUE};
    if (!CreatePipe(&reader.value, &writer.value, &inherit, 0) ||
        !SetHandleInformation(reader.value, HANDLE_FLAG_INHERIT, 0))
        throw std::runtime_error("Create diagnostics pipe");
    input.value = CreateFileW(L"NUL", GENERIC_READ, FILE_SHARE_READ | FILE_SHARE_WRITE, &inherit, OPEN_EXISTING, 0, nullptr);
    if (input.value == INVALID_HANDLE_VALUE) {
        input.value = nullptr;
        throw std::runtime_error("Open diagnostics input");
    }
    STARTUPINFOW startup{};
    startup.cb = sizeof(startup);
    startup.dwFlags = STARTF_USESTDHANDLES;
    startup.hStdInput = input.value;
    startup.hStdOutput = startup.hStdError = writer.value;
    PROCESS_INFORMATION child{};
    if (!CreateProcessW(checker.c_str(), &command[0], nullptr, nullptr, TRUE, CREATE_NO_WINDOW, nullptr,
        directory.c_str(), &startup, &child))
        Verify(GetLastError(), "Launch per-app probe");
    Handle process{child.hProcess}, thread{child.hThread};
    if (WaitForSingleObject(process.value, 65000) != WAIT_OBJECT_0) return L"Per-app test did not finish.";
    DWORD available = 0, read = 0;
    char buffer[2048]{};
    if (!PeekNamedPipe(reader.value, nullptr, 0, nullptr, &available, nullptr) || !available ||
        !ReadFile(reader.value, buffer, min(available, DWORD(sizeof(buffer) - 1)), &read, nullptr))
        return L"Per-app test returned no diagnostics.";
    return std::wstring(buffer, buffer + read);
}

std::wstring Connect(SOCKADDR_INET target, const SOCKADDR_INET* source = nullptr, ULONG index = 0) {
    struct Connection {
        SOCKET value = socket(AF_INET, SOCK_STREAM, IPPROTO_TCP);
        ~Connection() { if (value != INVALID_SOCKET) closesocket(value); }
    } connection;
    SOCKET s = connection.value;
    if (s == INVALID_SOCKET) return L"socket error";
    if (index) {
        DWORD networkIndex = htonl(index);
        if (setsockopt(s, IPPROTO_IP, IP_UNICAST_IF, reinterpret_cast<const char*>(&networkIndex), sizeof(networkIndex)))
            return L"interface error " + std::to_wstring(WSAGetLastError());
    }
    if (source && bind(s, reinterpret_cast<const sockaddr*>(&source->Ipv4), sizeof(source->Ipv4)))
        return L"bind error " + std::to_wstring(WSAGetLastError());
    u_long nonblocking = 1;
    if (ioctlsocket(s, FIONBIO, &nonblocking)) return L"nonblocking error";
    target.Ipv4.sin_port = htons(443);
    if (connect(s, reinterpret_cast<const sockaddr*>(&target.Ipv4), sizeof(target.Ipv4))) {
        if (WSAGetLastError() != WSAEWOULDBLOCK) return L"connect error " + std::to_wstring(WSAGetLastError());
        fd_set ready{}, failed{};
        FD_SET(s, &ready);
        FD_SET(s, &failed);
        timeval timeout{5, 0};
        if (select(0, nullptr, &ready, &failed, &timeout) <= 0) return L"no TCP reply";
        int error = 0, length = sizeof(error);
        if (getsockopt(s, SOL_SOCKET, SO_ERROR, reinterpret_cast<char*>(&error), &length))
            return L"status error " + std::to_wstring(WSAGetLastError());
        if (error) return L"connect error " + std::to_wstring(error);
    }
    sockaddr_in local{};
    int size = sizeof(local);
    return getsockname(s, reinterpret_cast<sockaddr*>(&local), &size) ? L"source unavailable" : Address(local.sin_addr);
}

std::wstring Run() {
    NET_LUID tunnel{};
    Verify(ConvertInterfaceAliasToLuid(L"ZapretWidgetWARP", &tunnel), "WARP adapter (connect WARP first)");
    ULONG tunnelIndex = 0;
    Verify(ConvertInterfaceLuidToIndex(&tunnel, &tunnelIndex), "WARP interface index");
    SOCKADDR_INET target{}, reference{}, tunnelAddress{}, internetAddress{};
    target.si_family = reference.si_family = AF_INET;
    InetPtonW(AF_INET, L"149.154.167.51", &target.Ipv4.sin_addr);
    InetPtonW(AF_INET, L"8.8.8.8", &reference.Ipv4.sin_addr);
    MIB_IPFORWARD_ROW2 tunnelRoute{}, internet{};
    Verify(GetBestRoute2(&tunnel, 0, nullptr, &target, 0, &tunnelRoute, &tunnelAddress), "Find WARP route");
    Verify(GetBestRoute2(nullptr, 0, nullptr, &reference, 0, &internet, &internetAddress), "Find internet route");
    if (internet.InterfaceLuid.Value == tunnel.Value || internet.DestinationPrefix.PrefixLength != 0 ||
        internet.NextHop.Ipv4.sin_addr.s_addr == 0 || tunnelRoute.DestinationPrefix.PrefixLength >= 32)
        throw std::runtime_error("Use the Telegram-only WARP profile and a direct IPv4 default route.");
    SOCKADDR_INET dnsTarget{}, dnsSource{};
    dnsTarget.si_family = AF_INET;
    InetPtonW(AF_INET, L"1.1.1.1", &dnsTarget.Ipv4.sin_addr);
    MIB_IPFORWARD_ROW2 dnsRoute{};
    Verify(GetBestRoute2(&tunnel, 0, nullptr, &dnsTarget, 0, &dnsRoute, &dnsSource), "Find DNS route in WARP");
    if (!dnsRoute.DestinationPrefix.PrefixLength || dnsRoute.DestinationPrefix.PrefixLength >= 32)
        throw std::runtime_error("Add 1.1.1.0/24 to the Telegram WARP routes for this test.");
    const auto warpIp = Address(tunnelAddress.Ipv4.sin_addr);
    const auto directIp = Address(internetAddress.Ipv4.sin_addr);
    auto before = Connect(target);
    if (before != warpIp) throw std::runtime_error("Baseline TCP did not use WARP. Clear existing app rules.");
    std::wstring normal, bound, forced, apps;
    {
        Route direct(internet.InterfaceLuid, target, internet.NextHop, 0);
        Route warp(tunnel, target, tunnelRoute.NextHop, 4096);
        Route dnsDirect(internet.InterfaceLuid, dnsTarget, internet.NextHop, 0);
        Route dnsWarp(tunnel, dnsTarget, dnsRoute.NextHop, 4096);
        normal = Connect(target);
        bound = Connect(target, &tunnelAddress);
        forced = Connect(target, &tunnelAddress, tunnelIndex);
        if (normal == directIp && bound == warpIp) apps = CheckApps();
        Verify(dnsWarp.Remove(), "Remove temporary WARP DNS route");
        Verify(dnsDirect.Remove(), "Remove temporary direct DNS route");
        Verify(warp.Remove(), "Remove temporary WARP route");
        Verify(direct.Remove(), "Remove temporary direct route");
    }
    auto after = Connect(target);
    return L"WARP: " + warpIp + L"   Direct: " + directIp + L"\n\n"
        L"Baseline: " + before + L"\nUnbound: " + normal + L"\nBound to WARP IP: " + bound +
        L"\nBound to WARP IP and interface: " + forced + L"\nAfter cleanup: " + after +
        L"\n\n" + apps;
}
}

int WINAPI wWinMain(HINSTANCE, HINSTANCE, PWSTR, int) {
    WSADATA winsock{};
    int error = WSAStartup(MAKEWORD(2, 2), &winsock);
    if (error) return error;
    try {
        auto result = Run();
        MessageBoxW(nullptr, result.c_str(), L"Inverse WARP · IPv4 route probe", MB_OK);
    } catch (const std::exception& ex) {
        MessageBoxA(nullptr, ex.what(), "Inverse WARP - probe stopped", MB_OK | MB_ICONERROR);
        WSACleanup();
        return 1;
    }
    WSACleanup();
    return 0;
}
