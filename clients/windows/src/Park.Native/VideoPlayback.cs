using System.Security.Cryptography.X509Certificates;
using Park.Native.Bindings;

namespace Park.Native;

/// <summary>播放器持有此对象直到离页。撤销会同时取消上游请求并注销回环地址。</summary>
public sealed class VideoPlayback : IDisposable
{
    private PlaybackSession? session;
    public Uri Address { get; }

    private VideoPlayback(PlaybackSession session)
    {
        this.session = session;
        Address = new Uri(session.LocalUrl());
    }

    public static Task<VideoPlayback> OpenAsync(string source, string manifest, string entries,
        string cacheDirectory, string proxy, CancellationToken cancellation) => OpenSessionAsync(request =>
        ParkFfiMethods.OpenHostVideo(source, manifest, entries, cacheDirectory, proxy, WindowsTrust.Roots(), request), cancellation);

    public static Task<VideoPlayback> OpenOfflineAsync(string databaseFile, ChapterKey key, CancellationToken cancellation) =>
        OpenSessionAsync(request =>
        {
            using var store = ProgressStore.OpenWindowsDatabase(databaseFile);
            return store.OfflineVideo(key, request);
        }, cancellation);

    public static Task<VideoPlayback> OpenBundleAsync(string databaseFile, ChapterKey key, string id, CancellationToken cancellation) =>
        OpenSessionAsync(request =>
        {
            using var store = ProgressStore.OpenWindowsDatabase(databaseFile);
            return store.OfflineBundleMedia(key, id, request);
        }, cancellation);

    private static Task<VideoPlayback> OpenSessionAsync(Func<Request, PlaybackSession> open, CancellationToken cancellation) => Task.Run(() =>
    {
        using var request = new Request();
        using var registration = cancellation.Register(request.Cancel);
        cancellation.ThrowIfCancellationRequested();
        var session = open(request);
        if (!cancellation.IsCancellationRequested) return new VideoPlayback(session);
        session.Revoke();
        session.Dispose();
        throw new OperationCanceledException(cancellation);
    }, cancellation);

    public void Dispose()
    {
        var current = Interlocked.Exchange(ref session, null);
        if (current is null) return;
        try { current.Revoke(); }
        finally { current.Dispose(); }
    }
}

public static class WindowsTrust
{
    public static byte[][] Roots()
    {
        using var store = new X509Store(StoreName.Root, StoreLocation.CurrentUser);
        store.Open(OpenFlags.ReadOnly);
        var roots = store.Certificates;
        try { return roots.Select(cert => cert.RawData).ToArray(); }
        finally { foreach (var cert in roots) cert.Dispose(); }
    }
}
