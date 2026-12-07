using System.IO;
using System.Threading;
using System.Threading.Tasks;
using System.Windows;

namespace Jarvis.Companion;

public partial class App : System.Windows.Application
{
    private const string SingleInstanceMutexName = @"Local\ProjectJARVIS_Companion_SingleInstance_v1";
    private const string ShowWindowEventName = @"Local\ProjectJARVIS_Companion_ShowWindow_v1";

    private Mutex? _instanceMutex;
    private EventWaitHandle? _showWindowEvent;
    private volatile bool _isExiting;

    public App()
    {
        DispatcherUnhandledException += (_, e) =>
        {
            LogCrash(e.Exception);
            e.Handled = true;
        };
        AppDomain.CurrentDomain.UnhandledException += (_, e) =>
        {
            if (e.ExceptionObject is Exception ex) LogCrash(ex);
        };
        TaskScheduler.UnobservedTaskException += (_, e) =>
        {
            LogCrash(e.Exception);
            e.SetObserved();
        };
    }

    protected override void OnStartup(StartupEventArgs e)
    {
        bool createdNew;
        _instanceMutex = new Mutex(true, SingleInstanceMutexName, out createdNew);

        if (!createdNew)
        {
            // Another instance is already running (possibly hidden in System Tray) — signal it to show & focus!
            try
            {
                using var evt = EventWaitHandle.OpenExisting(ShowWindowEventName);
                evt.Set();
            }
            catch { }
            Environment.Exit(0);
            return;
        }

        _showWindowEvent = new EventWaitHandle(false, EventResetMode.AutoReset, ShowWindowEventName);
        var listener = new Thread(() =>
        {
            while (!_isExiting)
            {
                try
                {
                    if (_showWindowEvent.WaitOne(1000) && !_isExiting)
                    {
                        Dispatcher.BeginInvoke(() =>
                        {
                            if (MainWindow is not null)
                            {
                                MainWindow.Show();
                                if (MainWindow.WindowState == WindowState.Minimized)
                                    MainWindow.WindowState = WindowState.Normal;
                                MainWindow.Activate();
                                MainWindow.Topmost = true;
                                MainWindow.Topmost = false;
                                MainWindow.Focus();
                            }
                        });
                    }
                }
                catch { }
            }
        })
        {
            IsBackground = true,
            Name = "JarvisSingleInstanceListener"
        };
        listener.Start();

        base.OnStartup(e);
    }

    protected override void OnExit(ExitEventArgs e)
    {
        _isExiting = true;
        try { _showWindowEvent?.Set(); _showWindowEvent?.Dispose(); } catch { }
        try { _instanceMutex?.ReleaseMutex(); _instanceMutex?.Dispose(); } catch { }
        base.OnExit(e);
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
