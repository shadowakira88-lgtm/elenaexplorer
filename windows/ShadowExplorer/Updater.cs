using System.Diagnostics;
using System.Net.Http.Headers;
using System.Reflection;
using System.Text.Json;

namespace ShadowExplorer;

/// <summary>Updates the exe from the "win-N" releases on GitHub.</summary>
public static class Updater
{
    private const string Api = "https://api.github.com/repos/shadowakira88-lgtm/elenaexplorer/releases?per_page=30";

    public sealed record Found(int Build, string Url);

    /// <summary>The exe made for this PC: a 32-bit Windows needs the 32-bit program.</summary>
    public static string AssetName => Environment.Is64BitProcess ? "ShadowExplorer.exe" : "ShadowExplorer32.exe";

    public static int CurrentBuild => Assembly.GetExecutingAssembly().GetName().Version?.Build ?? 0;

    private static HttpClient Http()
    {
        var h = new HttpClient { Timeout = TimeSpan.FromMinutes(10) };
        h.DefaultRequestHeaders.UserAgent.Add(new ProductInfoHeaderValue("ShadowExplorer", "1"));
        h.DefaultRequestHeaders.Accept.Add(new MediaTypeWithQualityHeaderValue("application/vnd.github+json"));
        return h;
    }

    /// <summary>The newest Windows build that is newer than this one, or null.</summary>
    public static async Task<Found?> Check(CancellationToken ct = default)
    {
        using var h = Http();
        using var d = JsonDocument.Parse(await h.GetStringAsync(Api, ct));
        Found? best = null;
        foreach (var r in d.RootElement.EnumerateArray())
        {
            var tag = r.GetProperty("tag_name").GetString() ?? "";
            if (!tag.StartsWith("win-") || !int.TryParse(tag[4..], out var n)) continue;
            if (r.TryGetProperty("draft", out var dr) && dr.GetBoolean()) continue;
            foreach (var a in r.GetProperty("assets").EnumerateArray())
            {
                if (a.GetProperty("name").GetString() != AssetName) continue;
                var url = a.GetProperty("browser_download_url").GetString() ?? "";
                if (url.Length > 0 && (best == null || n > best.Build)) best = new Found(n, url);
            }
        }
        return best != null && best.Build > CurrentBuild ? best : null;
    }

    /// <summary>Downloads the new exe, then starts a helper that swaps it in and restarts the app.</summary>
    public static async Task Install(Found f, IProgress<string> say, CancellationToken ct = default)
    {
        var exe = Environment.ProcessPath ?? throw new InvalidOperationException("Cannot find this program");
        var dir = Path.GetDirectoryName(exe)!;
        var neu = Path.Combine(dir, "ShadowExplorer.new");
        using (var h = Http())
        {
            if (!await DownloadParts(h, f.Url, neu, say, ct))
                await DownloadSingle(h, f.Url, neu, say, ct);
        }
        Swap(exe, neu);
    }

    /// <summary>Downloads in 6 range requests at once. Returns false when the server does not support ranges.</summary>
    private static async Task<bool> DownloadParts(HttpClient h, string url, string dest, IProgress<string> say, CancellationToken ct)
    {
        long total;
        try
        {
            using var req = new HttpRequestMessage(HttpMethod.Get, url);
            req.Headers.Range = new System.Net.Http.Headers.RangeHeaderValue(0, 0);
            using var r = await h.SendAsync(req, HttpCompletionOption.ResponseHeadersRead, ct);
            if ((int)r.StatusCode != 206) return false;
            total = r.Content.Headers.ContentRange?.Length ?? 0;
        }
        catch (Exception e) when (e is not OperationCanceledException)
        {
            return false;
        }
        if (total < 8L * 1024 * 1024) return false;

        const int Parts = 6;
        long got = 0;
        var chunk = (total + Parts - 1) / Parts;
        await using (var fs = new FileStream(dest, FileMode.Create, FileAccess.Write, FileShare.Write, 1, FileOptions.Asynchronous))
            fs.SetLength(total);

        var last = DateTime.MinValue;
        var tasks = Enumerable.Range(0, Parts).Select(async i =>
        {
            var from = i * chunk;
            var to = Math.Min(total - 1, from + chunk - 1);
            if (from > to) return;
            for (var attempt = 0; ; attempt++)
            {
                var pos = from;
                try
                {
                    using var req = new HttpRequestMessage(HttpMethod.Get, url);
                    req.Headers.Range = new System.Net.Http.Headers.RangeHeaderValue(from, to);
                    using var r = await h.SendAsync(req, HttpCompletionOption.ResponseHeadersRead, ct);
                    if ((int)r.StatusCode != 206) throw new IOException("Server stopped supporting parts");
                    await using var src = await r.Content.ReadAsStreamAsync(ct);
                    await using var fs = new FileStream(dest, FileMode.Open, FileAccess.Write, FileShare.Write, 1, FileOptions.Asynchronous);
                    fs.Seek(from, SeekOrigin.Begin);
                    var buf = new byte[128 * 1024];
                    int n;
                    while ((n = await src.ReadAsync(buf, ct)) > 0)
                    {
                        await fs.WriteAsync(buf.AsMemory(0, n), ct);
                        pos += n;
                        var g = Interlocked.Add(ref got, n);
                        if ((DateTime.UtcNow - last).TotalMilliseconds > 300)
                        {
                            last = DateTime.UtcNow;
                            say.Report($"Downloading update... {g * 100 / total}%");
                        }
                    }
                    if (pos <= to) throw new IOException("Connection closed early");
                    return;
                }
                catch (Exception e) when (e is not OperationCanceledException && attempt < 3)
                {
                    Interlocked.Add(ref got, -(pos - from));
                    await Task.Delay(1000, ct);
                }
            }
        }).ToArray();
        await Task.WhenAll(tasks);
        return true;
    }

    private static async Task DownloadSingle(HttpClient h, string url, string dest, IProgress<string> say, CancellationToken ct)
    {
        using var r = await h.GetAsync(url, HttpCompletionOption.ResponseHeadersRead, ct);
        r.EnsureSuccessStatusCode();
        var total = r.Content.Headers.ContentLength ?? 0;
        await using var src = await r.Content.ReadAsStreamAsync(ct);
        await using var dst = new FileStream(dest, FileMode.Create, FileAccess.Write, FileShare.None, 256 * 1024, true);
        var buf = new byte[256 * 1024];
        long got = 0;
        int n;
        var last = DateTime.MinValue;
        while ((n = await src.ReadAsync(buf, ct)) > 0)
        {
            await dst.WriteAsync(buf.AsMemory(0, n), ct);
            got += n;
            if ((DateTime.UtcNow - last).TotalMilliseconds > 300)
            {
                last = DateTime.UtcNow;
                say.Report(total > 0 ? $"Downloading update... {got * 100 / total}%" : $"Downloading update... {got / 1048576} MB");
            }
        }
    }

    /// <summary>A new exe received from a paired phone: copies it next to this exe and swaps it in after exit.</summary>
    public static void ApplyFile(string source)
    {
        var exe = Environment.ProcessPath ?? throw new InvalidOperationException("Cannot find this program");
        var neu = Path.Combine(Path.GetDirectoryName(exe)!, "ShadowExplorer.new");
        File.Copy(source, neu, true);
        Swap(exe, neu);
    }

    private static void Swap(string exe, string neu)
    {
        if (new FileInfo(neu).Length < 1_000_000) throw new IOException("The downloaded file is too small, try again");

        var cmd = Path.Combine(Path.GetTempPath(), "shadowexplorer-update.cmd");
        File.WriteAllText(cmd,
            "@echo off\r\n" +
            "set /a n=0\r\n" +
            ":l\r\n" +
            "ping 127.0.0.1 -n 2 >nul\r\n" +
            $"move /y \"{neu}\" \"{exe}\" >nul 2>&1\r\n" +
            "if errorlevel 1 (\r\n  set /a n+=1\r\n  if %n% LSS 40 goto l\r\n  exit /b 1\r\n)\r\n" +
            $"start \"\" \"{exe}\"\r\n" +
            "del \"%~f0\"\r\n");
        Process.Start(new ProcessStartInfo("cmd.exe", "/c \"" + cmd + "\"") { CreateNoWindow = true, UseShellExecute = false });
    }
}
