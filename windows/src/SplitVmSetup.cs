using System;
using System.ComponentModel;
using System.IO;
using System.Runtime.InteropServices;
using System.Security.Cryptography;
using System.Windows.Forms;

// Installs the verified driver as a demand-start service after elevation.
internal static class SplitVmSetup
{
    private const string Name = "ZapretWidgetSplitVm";
    private const string Sha256 = "10CF25BBCFE51FD663A1FEC88A98E9B858F3A579589BB2EC496B66E4FDD1B201";

    [DllImport("advapi32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    private static extern IntPtr OpenSCManager(string machine, string database, uint access);
    [DllImport("advapi32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    private static extern IntPtr CreateService(IntPtr manager, string name, string display, uint access,
        uint type, uint start, uint error, string binary, string group, IntPtr tag, string dependencies,
        string account, string password);
    [DllImport("advapi32.dll", SetLastError = true)]
    private static extern bool StartService(IntPtr service, uint count, IntPtr arguments);
    [DllImport("advapi32.dll", SetLastError = true)]
    private static extern bool DeleteService(IntPtr service);
    [DllImport("advapi32.dll")]
    private static extern bool CloseServiceHandle(IntPtr handle);

#if !WIDGET
    [STAThread]
    private static void Main()
    {
        try
        {
            using (var file = File.OpenRead(Path.Combine(AppDomain.CurrentDomain.BaseDirectory, "mullvad-split-tunnel.sys")))
                Install(file);
            MessageBox.Show("Драйвер 1.3.0.0 запущен. Правила пока не применены.", "WARP · тестовая VM");
        }
        catch (Exception ex)
        {
            MessageBox.Show(ex.Message, "WARP · ошибка установки", MessageBoxButtons.OK, MessageBoxIcon.Error);
        }
    }
#endif

    internal static void Install(Stream file)
    {
        if (file == null || file.Length != 98400) throw new InvalidDataException("Размер драйвера не совпал.");
        var image = new byte[98400];
        int offset = 0;
        while (offset < image.Length)
        {
            int read = file.Read(image, offset, image.Length - offset);
            if (read == 0) throw new EndOfStreamException();
            offset += read;
        }
        using (var sha = SHA256.Create())
            if (BitConverter.ToString(sha.ComputeHash(image)).Replace("-", "") != Sha256)
                throw new InvalidDataException("SHA-256 драйвера не совпал.");

        IntPtr manager = OpenSCManager(null, null, 0x0003);
        if (manager == IntPtr.Zero) throw new Win32Exception(Marshal.GetLastWin32Error());
        try
        {
            string target = Path.Combine(Environment.SystemDirectory, "drivers", "ZapretWidgetSplitVm.sys");
            using (var output = new FileStream(target, FileMode.CreateNew, FileAccess.Write, FileShare.None))
                output.Write(image, 0, image.Length);
            IntPtr service = IntPtr.Zero;
            bool started = false;
            try
            {
                service = CreateService(manager, Name, "ZapretWidget WARP split tunnel",
                    0x00010010, 1, 3, 1, target, null, IntPtr.Zero, null, null, null);
                if (service == IntPtr.Zero) throw new Win32Exception(Marshal.GetLastWin32Error());
                if (!StartService(service, 0, IntPtr.Zero)) throw new Win32Exception(Marshal.GetLastWin32Error());
                started = true;
            }
            finally
            {
                if (service != IntPtr.Zero)
                {
                    if (!started) DeleteService(service);
                    CloseServiceHandle(service);
                }
                if (!started) File.Delete(target);
            }
        }
        finally { CloseServiceHandle(manager); }
    }
}
