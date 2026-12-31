using System.Diagnostics;
using System.Security.Principal;

namespace ShadowExplorer;

/// <summary>Windows only lets a program that runs as administrator click and type into windows that run as administrator (Task Manager, installers).</summary>
internal static class Admin
{
    private const string TaskName = "ShadowExplorerAdmin";

    public static bool IsElevated
    {
        get
        {
            using var id = WindowsIdentity.GetCurrent();
            return new WindowsPrincipal(id).IsInRole(WindowsBuiltInRole.Administrator);
        }
    }

    /// <summary>Starts this program again with a Windows permission prompt. False when the person says no.</summary>
    public static bool Restart()
    {
        try
        {
            var exe = Environment.ProcessPath ?? throw new InvalidOperationException("Cannot find this program");
            Process.Start(new ProcessStartInfo(exe, "--again") { UseShellExecute = true, Verb = "runas" });
            return true;
        }
        catch (System.ComponentModel.Win32Exception)
        {
            return false;
        }
    }

    private static int Run(string args)
    {
        try
        {
            using var p = Process.Start(new ProcessStartInfo("schtasks.exe", args) { CreateNoWindow = true, UseShellExecute = false });
            p!.WaitForExit(15000);
            return p.ExitCode;
        }
        catch
        {
            return -1;
        }
    }

    public static bool StartsAsAdmin() => Run("/Query /TN " + TaskName) == 0;

    /// <summary>Starts with Windows, already as administrator and without a prompt (needs this program to run as administrator now).</summary>
    public static bool SetStartsAsAdmin(bool on)
    {
        if (!on) return Run("/Delete /TN " + TaskName + " /F") == 0;
        var exe = Environment.ProcessPath ?? "";
        return Run($"/Create /TN {TaskName} /TR \"\\\"{exe}\\\"\" /SC ONLOGON /RL HIGHEST /F") == 0;
    }
}
