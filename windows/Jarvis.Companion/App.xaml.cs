using System.IO;
using System.Windows;

namespace Jarvis.Companion;

public partial class App : System.Windows.Application
{
    public App()
    {
        DispatcherUnhandledException += (_, e) =>
        {
            LogCrash(e.Exception);
            System.Windows.MessageBox.Show($"JARVIS encountered an error: {e.Exception.Message}", "J.A.R.V.I.S.", MessageBoxButton.OK, MessageBoxImage.Warning);
            e.Handled = true;
        };
        AppDomain.CurrentDomain.UnhandledException += (_, e) =>
        {
            if (e.ExceptionObject is Exception ex) LogCrash(ex);
        };
    }

    private static void LogCrash(Exception ex)
    {
        try
        {
            string dir = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "ProjectJARVIS");
            Directory.CreateDirectory(dir);
            File.AppendAllText(Path.Combine(dir, "companion.log"), $"[{DateTimeOffset.Now:O}] {ex}\n\n");
        }
        catch { }
    }
}
