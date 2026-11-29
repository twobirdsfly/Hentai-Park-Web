using System.Text;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media.Imaging;
using Park.App.Services;
using Park.App.Shell;
using Park.App.Theme;
using Park.Core.Configuration;
using Park.Core.Localization;
using Park.Native;
using Park.Native.Bindings;
using Windows.Media.Core;
using Windows.Media.Playback;
using Windows.Storage;

namespace Park.App.Views;

internal sealed class OfflineBundleView
{
    private readonly MainWindow window;
    private readonly ChapterKey key;
    private readonly string title;
    private readonly string? parent;
    private string? selected;
    private readonly StackPanel body = new() { Padding = new Thickness(24), Spacing = 12 };
    private CancellationTokenSource? active;
    private VideoPlayback? playback;
    private MediaPlayer? player;
    private MediaPlayerElement? surface;

    private OfflineBundleView(MainWindow window, ChapterKey key, string title, string? parent, string? selected)
    {
        this.window = window;
        this.key = key;
        this.title = title;
        this.parent = parent;
        this.selected = selected;
    }

    public static FrameworkElement Create(MainWindow window, ChapterKey key, string title, string? parent = null, string? selected = null)
    {
        var page = new OfflineBundleView(window, key, title, parent, selected);
        var scroll = new ScrollViewer { Content = page.body };
        scroll.Loaded += async (_, _) => await page.ShowAsync();
        scroll.Unloaded += (_, _) => page.Close();
        return scroll;
    }

    private void Close()
    {
        active?.Cancel();
        active = null;
        surface?.SetMediaPlayer(null);
        surface = null;
        if (player is not null)
        {
            player.Pause();
            player.Source = null;
            player.Dispose();
            player = null;
        }
        playback?.Dispose();
        playback = null;
    }

    private async Task ShowAsync()
    {
        Close();
        using var request = new CancellationTokenSource();
        active = request;
        var token = request.Token;
        var database = AppHost.Instance.Database;
        body.Children.Clear();
        body.Children.Add(ParkKit.TonalButton(L.Tr("返回"), onClick: window.NavigateBackFromView));
        try
        {
            var book = await database.ReadBundleAsync(key, token);
            token.ThrowIfCancellationRequested();
            if (selected is null)
            {
                var heading = book.Entries.FirstOrDefault(e => e.Id == parent)?.Name ?? title;
                body.Children.Add(Text(heading));
                var attached = new HashSet<string>();
                if (parent is null)
                {
                    if (!book.Complete) body.Children.Add(Text(L.Tr("未完成")));
                    if (book.PreviewOnly) body.Children.Add(Text(L.Tr("受限内容，仅展示原站公开预览")));
                    foreach (var block in book.Blocks)
                    {
                        if (block.Kind == "text") body.Children.Add(Text(block.Text ?? ""));
                        else if (book.Entries.FirstOrDefault(e => e.Id == block.Asset) is { } node)
                        {
                            AddEntry(node);
                            attached.Add(node.Id);
                        }
                    }
                }
                foreach (var node in book.Entries.Where(e => e.Parent == parent && !attached.Contains(e.Id))) AddEntry(node);
                return;
            }
            var asset = book.Entries.First(e => e.Id == selected);
            body.Children.Add(Text(asset.Name));
            if (asset.Kind is "image" or "video")
            {
                var adjacent = book.Entries.Where(e => e.Parent == asset.Parent && e.Kind is "image" or "video").ToArray();
                var index = Array.FindIndex(adjacent, e => e.Id == selected);
                var navigation = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 8 };
                void Step(int offset, string label)
                {
                    int next = index + offset;
                    var control = ParkKit.TonalButton(L.Tr(label), onClick: async () =>
                    {
                        selected = adjacent[next].Id;
                        await ShowAsync();
                    });
                    control.IsEnabled = next >= 0 && next < adjacent.Length;
                    navigation.Children.Add(control);
                }
                Step(-1, "上一页");
                Step(1, "下一页");
                body.Children.Add(navigation);
            }
            if (asset.Kind is "audio" or "video")
            {
                var opened = await VideoPlayback.OpenBundleAsync(AppPaths.DatabaseFile, key, asset.Id, token);
                if (token.IsCancellationRequested) { opened.Dispose(); return; }
                playback = opened;
                player = new MediaPlayer { Source = MediaSource.CreateFromUri(opened.Address) };
                surface = new MediaPlayerElement { AreTransportControlsEnabled = true, Height = 320 };
                AutomationProperties.SetName(surface, asset.Name);
                surface.SetMediaPlayer(player);
                body.Children.Add(surface);
                player.Play();
                return;
            }
            if (asset.Kind == "subtitle")
            {
                var cues = await database.BundleCuesAsync(key, asset.Id, token);
                token.ThrowIfCancellationRequested();
                foreach (var cue in cues) body.Children.Add(Text(cue.Text));
                return;
            }
            var resource = await database.BundleAssetAsync(key, asset.Id, token);
            token.ThrowIfCancellationRequested();
            if (asset.Kind == "image")
            {
                var file = await StorageFile.GetFileFromPathAsync(resource.Path);
                using var stream = await file.OpenReadAsync();
                var bitmap = new BitmapImage { DecodePixelWidth = 1600 };
                await bitmap.SetSourceAsync(stream);
                token.ThrowIfCancellationRequested();
                var image = new Image { Source = bitmap };
                AutomationProperties.SetName(image, asset.Name);
                body.Children.Add(image);
            }
            else if (asset.Kind == "script")
            {
                using var input = File.OpenRead(resource.Path);
                if (input.Length > 2 * 1024 * 1024) throw new InvalidDataException();
                var bytes = new byte[checked((int)input.Length)];
                await input.ReadExactlyAsync(bytes, token);
                token.ThrowIfCancellationRequested();
                body.Children.Add(Text(new UTF8Encoding(false, true).GetString(bytes)));
            }
            else
            {
                var share = ParkKit.TonalButton(L.Tr("分享"));
                share.Click += async (_, _) =>
                {
                    share.IsEnabled = false;
                    try
                    {
                        var checkedFile = await database.BundleAssetAsync(key, asset.Id, CancellationToken.None);
                        var file = await StorageFile.GetFileFromPathAsync(checkedFile.Path);
                        if (share.IsLoaded) window.ShareFile(file);
                    }
                    catch { if (share.IsLoaded) body.Children.Add(Text(L.Tr("操作失败，请重试"))); }
                    finally { share.IsEnabled = true; }
                };
                body.Children.Add(share);
            }
        }
        catch (OperationCanceledException) when (token.IsCancellationRequested) { }
        catch
        {
            if (!token.IsCancellationRequested)
            {
                body.Children.Add(Text(L.Tr("离线文件不可用，请检查存储位置后重试")));
                body.Children.Add(ParkKit.TonalButton(L.Tr("重试"), onClick: async () => await ShowAsync()));
            }
        }
        finally { if (active == request) active = null; }
    }

    private void AddEntry(BundleEntry entry)
    {
        body.Children.Add(ParkKit.TonalButton(entry.Name, onClick: () =>
            window.NavigatePrimary(() => entry.Kind == "directory"
                ? Create(window, key, title, entry.Id)
                : Create(window, key, title, parent, entry.Id))));
    }

    private static TextBlock Text(string value) => new() { Text = value, TextWrapping = TextWrapping.Wrap, IsTextSelectionEnabled = true };
}
