using System;
using System.Net;
using System.Net.Sockets;
using System.Runtime.InteropServices;
using GoyDpi.Native;

internal static class Smoke
{
    static void Check(bool ok, string step)
    {
        if (!ok) throw new InvalidOperationException(step);
    }

    static void Expect(ulong sequence, EventKind kind)
    {
        CoreEvent item;
        Check(Core.PollEvent(out item) == Result.Ok && item.Sequence == sequence
            && item.Kind == kind, "event " + kind);
    }

    static void Main()
    {
        const string profile = "version=1\nport=0\nplan=direct\nmax_sessions=1\n";
        Check(Marshal.SizeOf(typeof(Stats)) == 56 && Marshal.SizeOf(typeof(CoreEvent)) == 24, "layout");
        Check(Core.AbiVersion == 1 && Core.Version.Length > 0
            && Core.Capabilities.Contains("\"schema\":1"), "metadata");
        Check(Core.Validate(null) == Result.Null && Core.Validate("") == Result.InvalidProfile
            && Core.Validate("\ud800") == Result.Utf8
            && Core.Validate(new string('\u0410', 8193)) == Result.TooLarge
            && Core.Validate(profile) == Result.Ok, "encoding");
        Check(Core.Reload(profile) == Result.NotStarted, "not started");
        Check(Core.Start(profile) == Result.Ok, "start");
        try
        {
            ushort port = Core.Port;
            Check(port != 0 && Core.Status == ServerState.Running, "status");
            Check(Core.Start(profile) == Result.AlreadyStarted, "duplicate start");
            Expect(1, EventKind.Started);
            using (var socket = new TcpClient())
            {
                socket.ReceiveTimeout = 3000;
                socket.Connect(IPAddress.Loopback, port);
                NetworkStream stream = socket.GetStream();
                stream.Write(new byte[] {5, 1, 0}, 0, 3);
                Check(stream.ReadByte() == 5 && stream.ReadByte() == 0, "SOCKS negotiation");
                Expect(2, EventKind.Admitted);
                Check(Core.Reload("bad") == Result.InvalidProfile, "invalid reload");
                Check(Core.Reload(profile.Replace("direct", "auto")) == Result.Ok
                    && Core.Port == port, "reload");
                Expect(3, EventKind.Reloaded);
                Stats stats;
                Check(Core.GetStats(out stats) == Result.Ok && stats.Active == 1
                    && stats.Admitted == 1 && stats.TcpUp == 0, "stats");
                CoreEvent item;
                Check(Core.PollEvent(out item) == Result.Empty, "queue empty");
            }
        }
        finally { Check(Core.Stop() == Result.Ok, "stop"); }
        Check(Core.Status == ServerState.Stopped && Core.Port == 0 && Core.Stop() == Result.Ok, "cleanup");
        Console.WriteLine("PASS: C# P/Invoke ABI v1, " + Core.Version);
    }
}
