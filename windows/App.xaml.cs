using System.IO;
using System.Windows;

namespace TellyHo;

public partial class App : Application
{
    Mutex? instance;
    internal static bool Smoke { get; private set; }
    protected override void OnStartup(StartupEventArgs e)
    {
        base.OnStartup(e);
#if SMOKE_TESTS
        Smoke = e.Args.Contains("--smoke");
#endif
        if (Smoke)
        {
            Storage.Root = Path.Combine(AppContext.BaseDirectory, "..", $"smoke-{Environment.ProcessId}-{Guid.NewGuid():N}");
            Directory.CreateDirectory(Storage.Root);
        }
        else
        {
            instance = new Mutex(true, @"Local\TellyHo.Windows.7", out bool first);
            if (!first)
            {
                MessageBox.Show("Telly Ho! is already running. Switch to it with Alt+Tab.", "Telly Ho!");
                Shutdown();
                return;
            }
        }
        DispatcherUnhandledException += (_, error) =>
        {
            if (Smoke) File.WriteAllText(Path.Combine(Storage.Root, "error.txt"), error.Exception.ToString());
            else MessageBox.Show("Telly Ho! couldn't finish that action. Please reopen the app.", "Telly Ho!");
            error.Handled = true;
            Shutdown(1);
        };
        var window = new Shell();
        MainWindow = window;
        window.Show();
    }
}
