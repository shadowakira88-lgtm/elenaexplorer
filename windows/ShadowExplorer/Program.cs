using System.Diagnostics;

namespace ShadowExplorer;

internal static class Program
{
    [STAThread]
    private static void Main()
    {
        using var mutex = new Mutex(true, "ShadowExplorer.SingleInstance", out var first);
        if (!first)
        {
            MessageBox.Show("Shadow Explorer is already running (look for its flame icon near the clock).", "Shadow Explorer");
            return;
        }
        ApplicationConfiguration.Initialize();
        RemoteDl.Init();
        Application.ThreadException += (_, e) => MessageBox.Show(e.Exception.Message, "Shadow Explorer");
        Application.Run(new MainForm());
    }
}
