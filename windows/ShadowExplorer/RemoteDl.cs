using System.Net;
using System.Net.Http;
using System.Net.Http.Headers;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;

namespace ShadowExplorer;

/// <summary>One file that a paired phone (Shadow Browser) asked this PC to download.</summary>
public sealed class DlJob
{
    public string Id { get; set; } = "";
    public string Url { get; set; } = "";
    /// <summary>Folder as the phones see it, like "/C:/Users/me/Downloads".</summary>
    public string Dir { get; set; } = "";
    public string? Name { get; set; }
    public string Title { get; set; } = "";
    public string? Hint { get; set; }
    public string From { get; set; } = "";
    public Dictionary<string, string> Headers { get; set; } = new();
    public string St { get; set; } = "queued"; // queued running waiting paused done failed
    public long Done { get; set; }
    public long Total { get; set; }
    public long Speed { get; set; }
    public string? Err { get; set; }
    public string? Note { get; set; }
    public string? Path { get; set; }
    public string? Etag { get; set; }
    public long Created { get; set; } = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
    /// <summary>"http" (a file link) or "yt" (a video page read by yt-dlp).</summary>
    public string Kind { get; set; } = "http";
    public string Fmt { get; set; } = "best";
    public string Subs { get; set; } = "";
    public string Alang { get; set; } = "";

    public bool Active => St is "queued" or "running" or "waiting";
}

/// <summary>
/// Direct downloads that phones ask this PC to do. The PC fetches the file itself, keeps a hidden .part file next to
/// the target and continues from it after a pause, a lost connection or a restart of this program.
/// </summary>
public static class RemoteDl
{
    internal sealed class Permanent(string m) : Exception(m);

    private static readonly object L = new();
    private static List<DlJob> _jobs = new();
    private static readonly Dictionary<string, CancellationTokenSource> Running = new();
    private static DateTime _lastSave = DateTime.MinValue;
    private const int MaxRunning = 3;

    private static readonly HttpClient Http = new(new SocketsHttpHandler
    {
        AllowAutoRedirect = true,
        ConnectTimeout = TimeSpan.FromSeconds(20),
        AutomaticDecompression = DecompressionMethods.None,
    }) { Timeout = Timeout.InfiniteTimeSpan };

    private static string FilePath => System.IO.Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), "ShadowExplorer", "remote_dl.json");

    public static int ActiveCount { get { lock (L) return _jobs.Count(j => j.Active); } }

    public static void Init()
    {
        try
        {
            if (File.Exists(FilePath))
                _jobs = JsonSerializer.Deserialize<List<DlJob>>(File.ReadAllText(FilePath)) ?? new();
        }
        catch { _jobs = new(); }
        lock (L)
        {
            foreach (var j in _jobs.Where(j => j.Active)) { j.St = "queued"; j.Speed = 0; j.Note = null; }
        }
        Kick();
    }

    internal static void Mutate(Action a) { lock (L) a(); }

    internal static void Save(bool force)
    {
        lock (L)
        {
            if (!force && (DateTime.UtcNow - _lastSave).TotalSeconds < 2) return;
            _lastSave = DateTime.UtcNow;
            try
            {
                Directory.CreateDirectory(System.IO.Path.GetDirectoryName(FilePath)!);
                File.WriteAllText(FilePath, JsonSerializer.Serialize(_jobs));
            }
            catch { }
        }
    }

    private static DlJob? Find(string id)
    {
        lock (L) return _jobs.FirstOrDefault(j => j.Id == id);
    }

    // ---- called by the file server ----

    public static JsonObject ToJson(DlJob j) => new()
    {
        ["id"] = j.Id, ["url"] = j.Url, ["dir"] = j.Dir, ["title"] = j.Title, ["from"] = j.From,
        ["st"] = j.St, ["done"] = j.Done, ["total"] = j.Total, ["speed"] = j.Speed,
        ["name"] = j.Name, ["hint"] = j.Hint, ["err"] = j.Err, ["note"] = j.Note, ["path"] = j.Path,
        ["created"] = j.Created,
    };

    public static JsonArray ListJson()
    {
        var a = new JsonArray();
        lock (L) foreach (var j in _jobs) a.Add(ToJson(j));
        return a;
    }

    /// <summary>Throws InvalidOperationException (bad request) with a message for the phone.</summary>
    public static DlJob Add(JsonObject body, string from)
    {
        var url = body["url"]?.GetValue<string>() ?? "";
        if (!url.StartsWith("http://") && !url.StartsWith("https://")) throw new InvalidOperationException("Not a web address");
        var dir = body["dir"]?.GetValue<string>() ?? "";
        if (dir.Length == 0) throw new InvalidOperationException("Missing folder");
        var job = new DlJob
        {
            Id = Guid.NewGuid().ToString("N")[..12],
            Url = url,
            Dir = dir,
            Title = body["title"]?.GetValue<string>() ?? "",
            From = from,
            Kind = body["kind"]?.GetValue<string>() == "yt" ? "yt" : "http",
            Fmt = body["fmt"]?.GetValue<string>() is { Length: > 0 } fm ? fm : "best",
            Subs = body["subs"]?.GetValue<string>() ?? "",
            Alang = body["alang"]?.GetValue<string>() ?? "",
        };
        var name = body["name"]?.GetValue<string>();
        if (!string.IsNullOrWhiteSpace(name)) job.Name = SafeName(name);
        var hint = body["hint"]?.GetValue<string>();
        if (!string.IsNullOrWhiteSpace(hint)) job.Hint = hint;
        if (body["headers"] is JsonObject h)
            foreach (var kv in h) if (kv.Value != null) job.Headers[kv.Key] = kv.Value.GetValue<string>();
        lock (L) _jobs.Insert(0, job);
        Save(true);
        Kick();
        return job;
    }

    public static void Pause(string id)
    {
        var j = Find(id) ?? throw new KeyNotFoundException("Unknown download");
        lock (L)
        {
            if (j.Active) { j.St = "paused"; j.Speed = 0; j.Note = null; }
            if (Running.TryGetValue(id, out var c)) c.Cancel();
        }
        Save(true);
    }

    public static void Resume(string id)
    {
        var j = Find(id) ?? throw new KeyNotFoundException("Unknown download");
        lock (L)
        {
            if (j.St is "paused" or "failed") { j.St = "queued"; j.Err = null; j.Note = null; }
        }
        Save(true);
        Kick();
    }

    public static void Cancel(string id)
    {
        DlJob? j;
        lock (L)
        {
            j = _jobs.FirstOrDefault(x => x.Id == id);
            if (j == null) return;
            if (Running.TryGetValue(id, out var c)) c.Cancel();
            _jobs.Remove(j);
        }
        Save(true);
        if (j.St != "done")
        {
            try { File.Delete(System.IO.Path.Combine(PcServer.ToWin(j.Dir), $".shadow-{id}.part")); } catch { }
            try { Directory.Delete(System.IO.Path.Combine(PcServer.ToWin(j.Dir), $".shadow-{id}.work"), true); } catch { }
        }
    }

    public static void ClearFinished()
    {
        lock (L) _jobs.RemoveAll(j => j.St == "done");
        Save(true);
    }

    // ---- running ----

    private static void Kick()
    {
        var start = new List<DlJob>();
        lock (L)
        {
            var free = MaxRunning - Running.Count;
            foreach (var j in _jobs.Where(x => x.St == "queued" && !Running.ContainsKey(x.Id)).OrderBy(x => x.Created))
            {
                if (free <= 0) break;
                Running[j.Id] = new CancellationTokenSource();
                start.Add(j);
                free--;
            }
        }
        foreach (var j in start)
        {
            var id = j.Id;
            CancellationToken ct;
            lock (L) ct = Running[id].Token;
            _ = Task.Run(async () =>
            {
                try { await RunJob(id, ct); }
                catch { }
                finally
                {
                    lock (L) Running.Remove(id);
                    Kick();
                }
            });
        }
    }

    private static async Task RunJob(string id, CancellationToken ct)
    {
        var fails = 0;
        long lastDone = -1;
        while (true)
        {
            ct.ThrowIfCancellationRequested();
            var j = Find(id);
            if (j == null || !j.Active) return;
            lock (L) { j.St = "running"; j.Err = null; j.Note = null; }
            Save(true);
            try
            {
                if (j.Kind == "yt") await RemoteYt.Run(j, ct); else await Fetch(j, ct);
                return;
            }
            catch (OperationCanceledException)
            {
                return;
            }
            catch (Permanent e)
            {
                lock (L) { j.St = "failed"; j.Err = e.Message; j.Speed = 0; j.Note = null; }
                Save(true);
                return;
            }
            catch (Exception e)
            {
                if (ct.IsCancellationRequested) return;
                if (j.Done > lastDone) { fails = 0; lastDone = j.Done; }
                fails++;
                if (fails > 20)
                {
                    lock (L) { j.St = "failed"; j.Err = "Stopped after many failed tries: " + e.Message; j.Speed = 0; j.Note = null; }
                    Save(true);
                    return;
                }
                var wait = Math.Min(60, 2 << Math.Min(fails, 5));
                lock (L) { j.St = "waiting"; j.Note = $"Connection problem, trying again in {wait}s"; j.Err = e.Message; j.Speed = 0; }
                Save(true);
                try { await Task.Delay(wait * 1000, ct); } catch (OperationCanceledException) { return; }
            }
        }
    }

    private static string HttpMessage(int code) => code switch
    {
        401 or 403 => $"The site refused the download ({code}). The link may only work on the phone that opened the page, or it has expired. Start it again from Shadow Browser.",
        404 or 410 => $"The file is no longer there ({code}). The link has expired. Start it again from Shadow Browser.",
        _ => $"The site answered with error {code}",
    };

    private static async Task Fetch(DlJob j, CancellationToken ct)
    {
        string dir;
        try { dir = PcServer.ToWin(j.Dir); }
        catch (Exception) { throw new Permanent("This folder is not allowed"); }
        try { Directory.CreateDirectory(dir); }
        catch (Exception e) { throw new Permanent("Cannot write to " + dir + ": " + e.Message); }
        var part = System.IO.Path.Combine(dir, $".shadow-{j.Id}.part");
        var have = File.Exists(part) ? new FileInfo(part).Length : 0L;

        using var req = new HttpRequestMessage(HttpMethod.Get, j.Url);
        foreach (var kv in j.Headers)
        {
            var k = kv.Key;
            if (k.Equals("Cookie-Page", StringComparison.OrdinalIgnoreCase) || k.Equals("Range", StringComparison.OrdinalIgnoreCase)
                || k.Equals("Host", StringComparison.OrdinalIgnoreCase) || k.Equals("Ext-Hint", StringComparison.OrdinalIgnoreCase)) continue;
            req.Headers.TryAddWithoutValidation(k, kv.Value);
        }
        if (have > 0)
        {
            req.Headers.Range = new RangeHeaderValue(have, null);
            if (!string.IsNullOrEmpty(j.Etag)) req.Headers.TryAddWithoutValidation("If-Range", j.Etag);
        }
        using var resp = await Http.SendAsync(req, HttpCompletionOption.ResponseHeadersRead, ct);
        var code = (int)resp.StatusCode;
        var cd = resp.Content.Headers.ContentDisposition;
        var mime = resp.Content.Headers.ContentType?.MediaType?.ToLowerInvariant();
        var finalUri = resp.RequestMessage?.RequestUri ?? new Uri(j.Url);

        if (code == 416)
        {
            var tot = resp.Content.Headers.ContentRange?.Length ?? -1;
            if (have > 0 && tot == have)
            {
                Finish(j, dir, part, cd, finalUri, mime);
                return;
            }
            try { File.Delete(part); } catch { }
            throw new IOException("The file changed on the server, starting again");
        }
        if (code is >= 400 and <= 499 && code != 408 && code != 429) throw new Permanent(HttpMessage(code));
        if (!resp.IsSuccessStatusCode) throw new IOException("HTTP " + code);
        if (mime == "text/html" && (j.Hint == "mp4" || (j.Name != null && System.IO.Path.HasExtension(j.Name) && j.Name.Length > 4)))
            throw new Permanent("The link gave a web page, not a file. It has probably expired. Start it again from Shadow Browser.");

        var append = code == 206 && have > 0;
        if (!append)
        {
            try { File.Delete(part); } catch { }
            have = 0;
        }
        long total = code == 206 ? (resp.Content.Headers.ContentRange?.Length ?? -1) : (resp.Content.Headers.ContentLength ?? -1);
        var etag = resp.Headers.ETag is { IsWeak: false } et ? et.Tag : resp.Content.Headers.LastModified?.ToString("R");
        var name = j.Name ?? NameFrom(cd, finalUri, j.Title, mime, j.Hint);
        lock (L)
        {
            j.Total = Math.Max(total, 0);
            j.Etag = etag;
            j.Done = have;
            j.Path = null;
            j.Note = null;
            if (string.IsNullOrEmpty(j.Title)) j.Title = name;
        }
        Save(true);

        var done = have;
        var lastT = DateTime.UtcNow;
        var lastB = done;
        await using (var fs = new FileStream(part, append ? FileMode.Append : FileMode.Create, FileAccess.Write, FileShare.Read, 256 * 1024, true))
        await using (var inp = await resp.Content.ReadAsStreamAsync(ct))
        {
            var buf = new byte[256 * 1024];
            while (true)
            {
                var n = await inp.ReadAsync(buf.AsMemory(0, buf.Length), ct);
                if (n <= 0) break;
                await fs.WriteAsync(buf.AsMemory(0, n), ct);
                done += n;
                var now = DateTime.UtcNow;
                if ((now - lastT).TotalMilliseconds >= 700)
                {
                    var sp = (long)((done - lastB) * 1000 / Math.Max(1.0, (now - lastT).TotalMilliseconds));
                    lock (L) { j.Done = done; j.Speed = sp; }
                    Save(false);
                    lastT = now;
                    lastB = done;
                }
            }
        }
        if (total > 0 && done != total) throw new IOException($"The connection closed early ({done} of {total} bytes)");
        lock (L) { j.Done = done; j.Speed = 0; }
        Finish(j, dir, part, cd, finalUri, mime);
    }

    private static void Finish(DlJob j, string dir, string part, ContentDispositionHeaderValue? cd, Uri uri, string? mime)
    {
        var name = j.Name ?? NameFrom(cd, uri, j.Title, mime, j.Hint);
        var dst = Unique(dir, name);
        File.Move(part, dst, true);
        var len = new FileInfo(dst).Length;
        lock (L)
        {
            j.St = "done"; j.Done = len; j.Total = len; j.Speed = 0; j.Path = PcServerPath(dst); j.Note = null; j.Err = null;
        }
        Save(true);
    }

    private static string PcServerPath(string full) => "/" + full.Replace('\\', '/');

    private static string Unique(string dir, string name)
    {
        var f = System.IO.Path.Combine(dir, name);
        if (!File.Exists(f)) return f;
        var b = System.IO.Path.GetFileNameWithoutExtension(name);
        var e = System.IO.Path.GetExtension(name);
        for (var i = 1; ; i++)
        {
            f = System.IO.Path.Combine(dir, $"{b} ({i}){e}");
            if (!File.Exists(f)) return f;
        }
    }

    private static string SafeName(string n)
    {
        var sb = new StringBuilder();
        var bad = System.IO.Path.GetInvalidFileNameChars();
        foreach (var c in n) sb.Append(Array.IndexOf(bad, c) >= 0 || c == ':' ? '_' : c);
        var s = sb.ToString().Trim().Trim('.');
        if (s.Length > 150) s = s[..150];
        return s.Length == 0 ? "file" : s;
    }

    private static string? ExtFor(string? mime) => mime switch
    {
        "video/mp4" => "mp4", "video/webm" => "webm", "video/x-matroska" => "mkv", "video/quicktime" => "mov",
        "audio/mpeg" => "mp3", "audio/mp4" => "m4a", "audio/ogg" => "ogg", "audio/webm" => "weba",
        "image/jpeg" => "jpg", "image/png" => "png", "image/gif" => "gif", "image/webp" => "webp",
        "application/pdf" => "pdf", "application/zip" => "zip", "application/vnd.android.package-archive" => "apk",
        _ => null,
    };

    private static string NameFrom(ContentDispositionHeaderValue? cd, Uri uri, string title, string? mime, string? hint)
    {
        string? name = cd?.FileNameStar ?? cd?.FileName;
        if (name != null) name = name.Trim().Trim('"');
        if (string.IsNullOrWhiteSpace(name))
        {
            var seg = uri.Segments.LastOrDefault(s => s.Trim('/').Length > 0)?.Trim('/');
            name = seg == null ? null : Uri.UnescapeDataString(seg);
        }
        var n = SafeName(string.IsNullOrWhiteSpace(name) ? title : name);
        var ext = System.IO.Path.GetExtension(n).TrimStart('.');
        if (ext.Length is < 1 or > 5)
        {
            var baseName = title.Length > 0 && (n == "file" || !n.Contains('.')) ? SafeName(title) : n;
            var m = ExtFor(mime);
            var use = m ?? hint;
            n = use != null ? baseName + "." + use : baseName;
        }
        return n;
    }
}
