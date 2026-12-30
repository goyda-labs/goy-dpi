using System;
using System.Runtime.InteropServices;
using System.Text;

namespace GoyDpi.Native
{
    public enum Result : int
    {
        Ok = 0, Null = 1, TooLarge = 2, Utf8 = 3, InvalidProfile = 4,
        UnsupportedPlatform = 5, AlreadyStarted = 6, PortBusy = 7,
        UnsupportedPlan = 8, Io = 9, NotStarted = 10, Empty = 11,
        Busy = 12, RestartRequired = 13, Internal = 255
    }

    public enum ServerState : int { Stopped = 0, Running = 1, Failed = 2, Internal = 255 }

    public enum EventKind : uint
    {
        Started = 1, Admitted = 2, Closed = 3, Limit = 4, HandshakeRejected = 5,
        ConnectFailed = 6, SessionError = 7, ServerError = 8, Reloaded = 9
    }

    [StructLayout(LayoutKind.Sequential)]
    public struct Stats
    {
        public ulong Admitted, Active, RejectedLimit, TcpUp, TcpDown, UdpUp, UdpDown;
    }

    [StructLayout(LayoutKind.Sequential)]
    public struct CoreEvent
    {
        public ulong Sequence, SessionId;
        public EventKind Kind;
        public uint Code;
    }

    // One server per native library. The host must call Stop before unloading.
    public static class Core
    {
        private const string Library = "goydpi_ffi";
        private static readonly UTF8Encoding Utf8 = new UTF8Encoding(false, true);
        private delegate Result ProfileCall(byte[] data, UIntPtr length);

        static Core()
        {
            if (AbiVersion != 1)
                throw new NotSupportedException("GoyDPI requires ABI v1");
        }

        public static uint AbiVersion { get { return goydpi_abi_version(); } }
        public static string Version { get { return CopyString(goydpi_v1_version()); } }
        public static string Capabilities { get { return CopyString(goydpi_v1_capabilities()); } }
        public static ushort Port { get { return goydpi_v1_port(); } }
        public static ServerState Status { get { return goydpi_v1_status(); } }
        public static Result Validate(string profile) { return Apply(profile, goydpi_v1_validate_profile); }
        public static Result Start(string profile) { return Apply(profile, goydpi_v1_start); }
        public static Result Reload(string profile) { return Apply(profile, goydpi_v1_reload); }
        public static Result Stop() { return goydpi_v1_stop(); }
        public static Result GetStats(out Stats stats) { return goydpi_v1_stats(out stats); }
        public static Result PollEvent(out CoreEvent item) { return goydpi_v1_poll_event(out item); }

        private static Result Apply(string profile, ProfileCall call)
        {
            if (profile == null) return Result.Null;
            if (profile.Length > 16384) return Result.TooLarge;
            try
            {
                int count = Utf8.GetByteCount(profile);
                if (count > 16384) return Result.TooLarge;
                // Keep the address non-null even for the empty profile.
                byte[] data = count == 0 ? new byte[1] : Utf8.GetBytes(profile);
                return call(data, new UIntPtr((uint)count));
            }
            catch (EncoderFallbackException) { return Result.Utf8; }
        }

        private static string CopyString(IntPtr address)
        {
            if (address == IntPtr.Zero) throw new InvalidOperationException("Native string unavailable");
            int length = 0;
            while (Marshal.ReadByte(address, length) != 0) length++;
            byte[] data = new byte[length];
            Marshal.Copy(address, data, 0, length);
            return Utf8.GetString(data);
        }

        [DefaultDllImportSearchPaths(DllImportSearchPath.AssemblyDirectory | DllImportSearchPath.System32)]
        [DllImport(Library, CallingConvention = CallingConvention.Cdecl, ExactSpelling = true)]
        private static extern uint goydpi_abi_version();

        [DefaultDllImportSearchPaths(DllImportSearchPath.AssemblyDirectory | DllImportSearchPath.System32)]
        [DllImport(Library, CallingConvention = CallingConvention.Cdecl, ExactSpelling = true)]
        private static extern IntPtr goydpi_v1_version();

        [DefaultDllImportSearchPaths(DllImportSearchPath.AssemblyDirectory | DllImportSearchPath.System32)]
        [DllImport(Library, CallingConvention = CallingConvention.Cdecl, ExactSpelling = true)]
        private static extern IntPtr goydpi_v1_capabilities();

        [DefaultDllImportSearchPaths(DllImportSearchPath.AssemblyDirectory | DllImportSearchPath.System32)]
        [DllImport(Library, CallingConvention = CallingConvention.Cdecl, ExactSpelling = true)]
        private static extern Result goydpi_v1_validate_profile([In] byte[] data, UIntPtr length);

        [DefaultDllImportSearchPaths(DllImportSearchPath.AssemblyDirectory | DllImportSearchPath.System32)]
        [DllImport(Library, CallingConvention = CallingConvention.Cdecl, ExactSpelling = true)]
        private static extern Result goydpi_v1_start([In] byte[] data, UIntPtr length);

        [DefaultDllImportSearchPaths(DllImportSearchPath.AssemblyDirectory | DllImportSearchPath.System32)]
        [DllImport(Library, CallingConvention = CallingConvention.Cdecl, ExactSpelling = true)]
        private static extern Result goydpi_v1_reload([In] byte[] data, UIntPtr length);

        [DefaultDllImportSearchPaths(DllImportSearchPath.AssemblyDirectory | DllImportSearchPath.System32)]
        [DllImport(Library, CallingConvention = CallingConvention.Cdecl, ExactSpelling = true)]
        private static extern Result goydpi_v1_stop();

        [DefaultDllImportSearchPaths(DllImportSearchPath.AssemblyDirectory | DllImportSearchPath.System32)]
        [DllImport(Library, CallingConvention = CallingConvention.Cdecl, ExactSpelling = true)]
        private static extern ServerState goydpi_v1_status();

        [DefaultDllImportSearchPaths(DllImportSearchPath.AssemblyDirectory | DllImportSearchPath.System32)]
        [DllImport(Library, CallingConvention = CallingConvention.Cdecl, ExactSpelling = true)]
        private static extern ushort goydpi_v1_port();

        [DefaultDllImportSearchPaths(DllImportSearchPath.AssemblyDirectory | DllImportSearchPath.System32)]
        [DllImport(Library, CallingConvention = CallingConvention.Cdecl, ExactSpelling = true)]
        private static extern Result goydpi_v1_stats(out Stats stats);

        [DefaultDllImportSearchPaths(DllImportSearchPath.AssemblyDirectory | DllImportSearchPath.System32)]
        [DllImport(Library, CallingConvention = CallingConvention.Cdecl, ExactSpelling = true)]
        private static extern Result goydpi_v1_poll_event(out CoreEvent item);

    }
}
