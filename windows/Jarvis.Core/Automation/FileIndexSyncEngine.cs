using Jarvis.Core.Models;

namespace Jarvis.Core.Automation;

/// <summary>
/// Watches explicitly allowlisted Windows folders for real-time edits (create/modify/rename/delete)
/// and maintains an up-to-date metadata catalog so the paired OnePlus 13 always knows what files
/// exist on the laptop — even after the laptop is shut down.
/// Never watches or indexes outside the explicit folder allowlist.
/// </summary>
public sealed class FileIndexSyncEngine : IDisposable
{
    private readonly string _deviceId;
    private readonly string _deviceName;
    private readonly IReadOnlyDictionary<string, string> _allowedFolders;
    private readonly List<FileSystemWatcher> _watchers = new();
    private readonly object _syncLock = new();
    private Timer? _debounceTimer;

    public FileIndexSnapshot LatestSnapshot { get; private set; }
    public event Action<FileIndexSnapshot>? OnIndexUpdated;

    public FileIndexSyncEngine(
        string deviceId,
        string deviceName,
        IReadOnlyDictionary<string, string> allowedFolders)
    {
        _deviceId = deviceId;
        _deviceName = deviceName;
        _allowedFolders = allowedFolders;
        LatestSnapshot = BuildSnapshot();
    }

    public void StartWatching()
    {
        StopWatching();
        foreach (var kv in _allowedFolders)
        {
            if (!Directory.Exists(kv.Value)) continue;
            try
            {
                var watcher = new FileSystemWatcher(kv.Value)
                {
                    IncludeSubdirectories = true,
                    NotifyFilter = NotifyFilters.FileName | NotifyFilters.LastWrite | NotifyFilters.Size | NotifyFilters.DirectoryName,
                    EnableRaisingEvents = true
                };
                watcher.Created += OnFsChanged;
                watcher.Changed += OnFsChanged;
                watcher.Deleted += OnFsChanged;
                watcher.Renamed += OnFsChanged;
                watcher.Error += OnWatcherError;
                _watchers.Add(watcher);
            }
            catch
            {
                // Skip inaccessible folder gracefully
            }
        }
    }

    public void StopWatching()
    {
        foreach (var w in _watchers)
        {
            try { w.EnableRaisingEvents = false; w.Dispose(); } catch { }
        }
        _watchers.Clear();
    }

    public FileIndexSnapshot RefreshNow()
    {
        var snap = BuildSnapshot();
        LatestSnapshot = snap;
        OnIndexUpdated?.Invoke(snap);
        return snap;
    }

    private void OnWatcherError(object sender, ErrorEventArgs e)
    {
        // Recover gracefully from FileSystemWatcher buffer overflow or transient folder errors
        try
        {
            if (sender is FileSystemWatcher w)
            {
                w.EnableRaisingEvents = false;
                w.EnableRaisingEvents = true;
            }
        }
        catch { }
    }

    private void OnFsChanged(object sender, FileSystemEventArgs e)
    {
        lock (_syncLock)
        {
            _debounceTimer?.Dispose();
            _debounceTimer = new Timer(_ =>
            {
                try
                {
                    var snap = BuildSnapshot();
                    LatestSnapshot = snap;
                    OnIndexUpdated?.Invoke(snap);
                }
                catch { }
            }, null, 900, Timeout.Infinite);
        }
    }

    private FileIndexSnapshot BuildSnapshot()
    {
        var entries = new List<FileIndexEntry>();
        const int maxPerFolder = 150;

        foreach (var kv in _allowedFolders)
        {
            string alias = kv.Key;
            string root = kv.Value;
            if (!Directory.Exists(root)) continue;

            try
            {
                var files = Directory.EnumerateFiles(root, "*", new EnumerationOptions
                {
                    IgnoreInaccessible = true,
                    RecurseSubdirectories = true,
                    MaxRecursionDepth = 3
                })
                .Select(path =>
                {
                    try { return new FileInfo(path); } catch { return null; }
                })
                .Where(fi => fi is not null && !fi.Attributes.HasFlag(FileAttributes.Hidden) && !fi.Name.EndsWith(".jarvispart", StringComparison.OrdinalIgnoreCase))
                .OrderByDescending(fi => fi!.LastWriteTimeUtc)
                .Take(maxPerFolder);

                foreach (var fi in files)
                {
                    if (fi is null) continue;
                    string rel = Path.GetRelativePath(root, fi.FullName).Replace('\\', '/');
                    entries.Add(new FileIndexEntry(
                        FolderAlias: alias,
                        FileName: fi.Name,
                        RelativePath: rel,
                        SizeBytes: fi.Length,
                        LastModifiedUtc: new DateTimeOffset(fi.LastWriteTimeUtc, TimeSpan.Zero),
                        Extension: fi.Extension.ToLowerInvariant()
                    ));
                }
            }
            catch { }
        }

        return new FileIndexSnapshot(
            DeviceId: _deviceId,
            DeviceName: _deviceName,
            CapturedAtUtc: DateTimeOffset.UtcNow,
            TotalFiles: entries.Count,
            Files: entries
        );
    }

    public void Dispose()
    {
        StopWatching();
        _debounceTimer?.Dispose();
    }
}
