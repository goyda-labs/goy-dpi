// Experimental user-mode controller for Mullvad split-tunnel ABI 1.3.
// Use with an already installed, signed 1.3 driver in the test VM.
#define WIN32_LEAN_AND_MEAN
#include <winsock2.h>
#include <ws2tcpip.h>
#include <windows.h>
#include <winioctl.h>
#include <objbase.h>
#include <fwpmu.h>
#include <tlhelp32.h>
#include <iphlpapi.h>
#include <cstdint>
#include <cstring>
#include <iostream>
#include <stdexcept>
#include <string>
#include <vector>

#pragma comment(lib, "fwpuclnt.lib")
#pragma comment(lib, "ole32.lib")
#pragma comment(lib, "ws2_32.lib")
#pragma comment(lib, "iphlpapi.lib")

namespace {
struct Header { size_t count, size; };
struct Image { size_t offset; USHORT length; };
struct ProcessImage { ULONG_PTR pid, parent; size_t offset; USHORT length; };
struct Sublayers { GUID baseline, dns; };
struct Addresses { IN_ADDR tunnel4, internet4; IN6_ADDR tunnel6, internet6; };
static_assert(sizeof(Image) == 16 && sizeof(ProcessImage) == 32, "Requires x64");

struct Handle {
    HANDLE value;
    explicit Handle(HANDLE h) : value(h) {}
    ~Handle() { if (value && value != INVALID_HANDLE_VALUE) CloseHandle(value); }
    Handle(const Handle&) = delete;
};

void Check(bool ok, const char* operation) {
    if (!ok) throw std::runtime_error(std::string(operation) + ": " + std::to_string(GetLastError()));
}

void WfpCheck(DWORD result, const char* operation) {
    if (result != ERROR_SUCCESS) throw std::runtime_error(std::string(operation) + ": " + std::to_string(result));
}

template<class Entry>
std::vector<uint8_t> Pack(const std::vector<Entry>& entries, const std::wstring& names) {
    Header header{ entries.size(), sizeof(Header) + entries.size() * sizeof(Entry) + names.size() * sizeof(wchar_t) };
    std::vector<uint8_t> buffer(header.size, 0);
    memcpy(buffer.data(), &header, sizeof(header));
    if (!entries.empty()) memcpy(buffer.data() + sizeof(header), entries.data(), entries.size() * sizeof(Entry));
    if (!names.empty()) memcpy(buffer.data() + sizeof(header) + entries.size() * sizeof(Entry), names.data(), names.size() * sizeof(wchar_t));
    return buffer;
}

std::vector<uint8_t> ProcessPayload() {
    Handle snapshot(CreateToolhelp32Snapshot(TH32CS_SNAPPROCESS, 0));
    Check(snapshot.value != INVALID_HANDLE_VALUE, "CreateToolhelp32Snapshot");
    PROCESSENTRY32W row{};
    row.dwSize = sizeof(row);
    Check(Process32FirstW(snapshot.value, &row) != FALSE, "Process32First");
    std::vector<ProcessImage> entries;
    std::wstring names;
    do {
        wchar_t path[32768]{};
        DWORD length = ARRAYSIZE(path);
        Handle process(OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, FALSE, row.th32ProcessID));
        if (!process.value || !QueryFullProcessImageNameW(process.value, PROCESS_NAME_NATIVE, path, &length) ||
            length > USHRT_MAX / sizeof(wchar_t)) length = 0;
        entries.push_back({ row.th32ProcessID, row.th32ParentProcessID, names.size() * sizeof(wchar_t),
            static_cast<USHORT>(length * sizeof(wchar_t)) });
        names.append(path, length);
    } while (Process32NextW(snapshot.value, &row));
    Check(GetLastError() == ERROR_NO_MORE_FILES, "Process32Next");
    return Pack(entries, names);
}

std::wstring NativePath(const std::wstring& path) {
    if (path.size() < 5 || path[1] != L':' || path[2] != L'\\' ||
        _wcsicmp(path.c_str() + path.size() - 4, L".exe") != 0)
        throw std::runtime_error("Use an absolute local .exe path");
    wchar_t full[32768]{}, volume[32768]{};
    DWORD length = GetFullPathNameW(path.c_str(), ARRAYSIZE(full), full, nullptr);
    Check(length && length < ARRAYSIZE(full), "GetFullPathName");
    DWORD attributes = GetFileAttributesW(full);
    Check(attributes != INVALID_FILE_ATTRIBUTES && !(attributes & FILE_ATTRIBUTE_DIRECTORY), "Executable path");
    Check(QueryDosDeviceW(std::wstring(full, 2).c_str(), volume, ARRAYSIZE(volume)) != 0, "QueryDosDevice");
    return std::wstring(volume) + (full + 2);
}

struct Firewall {
    HANDLE engine = nullptr;
    std::vector<GUID> owned;
    ~Firewall() {
        if (!engine) return;
        for (const auto& key : owned) FwpmSubLayerDeleteByKey0(engine, &key);
        FwpmEngineClose0(engine);
    }
    void Open() {
        FWPM_SESSION0 session{};
        // The kernel driver registers filters from another WFP session.
        WfpCheck(FwpmEngineOpen0(nullptr, RPC_C_AUTHN_WINNT, nullptr, &session, &engine), "Open WFP session");
    }
    void Add(GUID key, wchar_t* label, UINT16 weight) {
        FWPM_SUBLAYER0 layer{};
        layer.subLayerKey = key;
        layer.displayData.name = label;
        layer.weight = weight;
        WfpCheck(FwpmSubLayerAdd0(engine, &layer, nullptr), "Create WFP sublayer");
        owned.push_back(key);
    }
};

struct InverseRoute {
    MIB_IPFORWARD_ROW2 row{};
    IN_ADDR physical{};
    IN_ADDR tunnel{};
    bool installed = false;
    ~InverseRoute() { Remove(); }

    void Remove() {
        if (installed && DeleteIpForwardEntry2(&row) == NO_ERROR) installed = false;
    }

    bool IsDirect() const {
        SOCKADDR_INET target{}, source{};
        MIB_IPFORWARD_ROW2 best{};
        target.si_family = AF_INET;
        InetPtonW(AF_INET, L"8.8.8.8", &target.Ipv4.sin_addr);
        return GetBestRoute2(nullptr, 0, nullptr, &target, 0, &best, &source) == NO_ERROR &&
            best.DestinationPrefix.PrefixLength == 0 && best.InterfaceLuid.Value != row.InterfaceLuid.Value &&
            source.Ipv4.sin_addr.s_addr == physical.s_addr;
    }

    bool TunnelAddressPresent() const {
        MIB_UNICASTIPADDRESS_ROW address{};
        InitializeUnicastIpAddressEntry(&address);
        address.InterfaceLuid = row.InterfaceLuid;
        address.Address.si_family = AF_INET;
        address.Address.Ipv4.sin_addr = tunnel;
        return GetUnicastIpAddressEntry(&address) == NO_ERROR;
    }

    void Add(IN_ADDR directAddress, IN_ADDR warpAddress) {
        physical = directAddress;
        tunnel = warpAddress;
        InitializeIpForwardEntry(&row);
        WfpCheck(ConvertInterfaceAliasToLuid(L"ZapretWidgetWARP", &row.InterfaceLuid), "Find WARP adapter");
        if (!IsDirect() || !TunnelAddressPresent()) throw std::runtime_error("IPv4 adapters changed");
        row.DestinationPrefix.Prefix.si_family = AF_INET;
        row.NextHop.si_family = AF_INET;
        row.Metric = 4096;
        row.Protocol = MIB_IPPROTO_NETMGMT;
        row.ValidLifetime = row.PreferredLifetime = 8;
        WfpCheck(CreateIpForwardEntry2(&row), "Create WARP route");
        installed = true;
        if (!IsDirect()) throw std::runtime_error("Direct route must remain preferred");
    }

};

void Control(HANDLE device, unsigned function, void* input = nullptr, DWORD size = 0) {
    DWORD returned = 0;
    DWORD code = CTL_CODE(0x8000u, function, function == 8 || function == 11 ? METHOD_NEITHER : METHOD_BUFFERED, FILE_ANY_ACCESS);
    if (!DeviceIoControl(device, code, input, size, nullptr, 0, &returned, nullptr))
        throw std::runtime_error("Driver command " + std::to_string(function) + ": Win32 " + std::to_string(GetLastError()));
}
}

int wmain(int argc, wchar_t** argv) {
    try {
        if (argc == 2 && wcscmp(argv[1], L"--self-test") == 0) {
            auto payload = Pack(std::vector<Image>{ {0, 4} }, L"ab");
            if (payload.size() != 36 || ProcessPayload().size() < sizeof(Header)) return 1;
            return 0;
        }
        bool inverse = argc >= 5 && wcscmp(argv[1], L"--watch-inverse") == 0;
        bool watch = inverse || (argc >= 5 && wcscmp(argv[1], L"--watch-warp") == 0);
        if (!watch && (argc != 5 || wcscmp(argv[1], L"--driver-abi-1.3") != 0))
            throw std::runtime_error("Expected tunnel IPv4, internet IPv4 and executable paths");
        Addresses addresses{};
        if (InetPtonW(AF_INET, argv[2], &addresses.tunnel4) != 1 ||
            InetPtonW(AF_INET, argv[3], &addresses.internet4) != 1 ||
            !addresses.tunnel4.S_un.S_addr || !addresses.internet4.S_un.S_addr ||
            addresses.tunnel4.S_un.S_addr == addresses.internet4.S_un.S_addr)
            throw std::runtime_error("Supply distinct, nonzero IPv4 addresses for both adapters");
        auto processes = ProcessPayload();
        std::vector<Image> images;
        std::wstring names;
        for (int i = 4; i < argc; ++i) {
            auto path = NativePath(argv[i]);
            if (path.size() > USHRT_MAX / sizeof(wchar_t)) throw std::runtime_error("Executable path too long");
            images.push_back({names.size() * sizeof(wchar_t), static_cast<USHORT>(path.size() * sizeof(wchar_t))});
            names += path;
        }
        auto rules = Pack(images, names);
        Firewall firewall;
        Handle device(CreateFileW(L"\\\\.\\MULLVADSPLITTUNNEL", GENERIC_READ | GENERIC_WRITE, 0, nullptr, OPEN_EXISTING, 0, nullptr));
        Check(device.value != INVALID_HANDLE_VALUE, "Open exclusive split-tunnel driver handle");
        DWORD length = 0;
        size_t state = 0;
        Check(DeviceIoControl(device.value, CTL_CODE(0x8000u, 9, METHOD_BUFFERED, FILE_ANY_ACCESS),
            nullptr, 0, &state, sizeof(state), &length, nullptr) != FALSE && length == sizeof(state) && state == 1,
            "Driver must be fresh and idle");
        Sublayers layers{};
        WfpCheck(CoCreateGuid(&layers.baseline), "Create baseline GUID");
        WfpCheck(CoCreateGuid(&layers.dns), "Create DNS GUID");
        firewall.Open();
        wchar_t baseline[] = L"ZapretWidget VM baseline";
        wchar_t dns[] = L"ZapretWidget VM DNS";
        firewall.Add(layers.baseline, baseline, 0x100);
        firewall.Add(layers.dns, dns, 0x101);
        Control(device.value, 1, &layers, sizeof(layers));
        bool configured = false;
        InverseRoute route;
        bool networkChanged = false;
        try {
            if (inverse) {
                route.Add(addresses.internet4, addresses.tunnel4);
                std::swap(addresses.tunnel4, addresses.internet4);
            }
            Control(device.value, 3, processes.data(), static_cast<DWORD>(processes.size()));
            Control(device.value, 4, &addresses, sizeof(addresses));
            Control(device.value, 6, rules.data(), static_cast<DWORD>(rules.size()));
            configured = true;
            if (watch) {
                SC_HANDLE manager = OpenSCManagerW(nullptr, nullptr, SC_MANAGER_CONNECT);
                SC_HANDLE service = manager ? OpenServiceW(manager, L"AmneziaWGTunnel$ZapretWidgetWARP", SERVICE_QUERY_STATUS) : nullptr;
                SERVICE_STATUS status{};
                if (service && QueryServiceStatus(service, &status) && status.dwCurrentState == SERVICE_RUNNING)
                    std::cout << "Rule applied." << std::endl;
                ULONGLONG renewAt = GetTickCount64() + 2000;
                while (service && QueryServiceStatus(service, &status) && status.dwCurrentState == SERVICE_RUNNING) {
                    if (inverse) {
                        ULONGLONG now = GetTickCount64();
                        networkChanged = !route.IsDirect() || !route.TunnelAddressPresent() ||
                            (now >= renewAt && SetIpForwardEntry2(&route.row) != NO_ERROR);
                        if (networkChanged) break;
                        if (now >= renewAt) renewAt = now + 2000;
                    }
                    Sleep(250);
                }
                if (service) CloseServiceHandle(service);
                if (manager) CloseServiceHandle(manager);
            } else {
                std::cout << "Rule applied. Keep this process open while testing. Press Enter to clear it." << std::endl;
                std::string line;
                std::getline(std::cin, line);
            }
            Control(device.value, 8);
            configured = false;
        } catch (...) {
            if (configured) { try { Control(device.value, 8); } catch (...) {} }
            try { Control(device.value, 11); } catch (...) {}
            throw;
        }
        Control(device.value, 11);
        if (networkChanged) {
            route.Remove();
            SC_HANDLE manager = OpenSCManagerW(nullptr, nullptr, SC_MANAGER_CONNECT);
            SC_HANDLE service = manager ? OpenServiceW(manager, L"AmneziaWGTunnel$ZapretWidgetWARP", SERVICE_STOP) : nullptr;
            SERVICE_STATUS status{};
            if (service) {
                ControlService(service, SERVICE_CONTROL_STOP, &status);
                CloseServiceHandle(service);
            }
            if (manager) CloseServiceHandle(manager);
        }
        std::cout << "Rule cleared." << std::endl;
        return 0;
    } catch (const std::exception& error) {
        std::cerr << error.what() << std::endl;
        return 1;
    }
}
