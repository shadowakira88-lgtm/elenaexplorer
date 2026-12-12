using System.Diagnostics;
using System.IO.Compression;
using System.Net.Http;
using System.Text;
using System.Text.RegularExpressions;

namespace ShadowExplorer;

/// <summary>yt-dlp on this PC: downloads the video of a web page for a paired phone. The tools are fetched on first use.</summary>
public static class RemoteYt
{
    private static readonly SemaphoreSlim ToolLock = new(1, 1);
    private static readonly HttpClient Http = new() { Timeout = TimeSpan.FromMinutes(20) };

    private static string ToolsDir => Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), "ShadowExplorer", "tools");

    private static string YtExe => Path.Combine(ToolsDir, "yt-dlp.exe");
    private static string FfExe => Path.Combine(ToolsDir, "ffmpeg.exe");

    private static void Note(DlJob j, string? n) => RemoteDl.Mutate(() => { j.Note = n; });

    private static async Task Download(string url, string to, CancellationToken ct)
    {
        var tmp = to + ".tmp";
        using (var r = await Http.GetAsync(url, HttpCompletionOption.ResponseHeadersRead, ct))
        {
            r.EnsureSuccessStatusCode();
            await using var fs = new FileStream(tmp, FileMode.Create, FileAccess.Write, FileShare.None, 256 * 1024, true);
            await using var s = await r.Content.ReadAsStreamAsync(ct);
            await s.CopyToAsync(fs, 256 * 1024, ct);
        }
        File.Move(tmp, to, true);
    }

    private static async Task EnsureTools(DlJob j, CancellationToken ct)
    {
        await ToolLock.WaitAsync(ct);
        try
        {
            Directory.CreateDirectory(ToolsDir);
            if (!File.Exists(YtExe))
            {
                Note(j, "Getting the video downloader (first time only)...");
                await Download("https://github.com/yt-dlp/yt-dlp/releases/latest/download/yt-dlp.exe", YtExe, ct);
            }
            else if ((DateTime.UtcNow - File.GetLastWriteTimeUtc(YtExe)).TotalDays > 3)
            {
                // sites change often: refresh about every 3 days
                try
                {
                    var psi = new ProcessStartInfo(YtExe, "-U") { UseShellExecute = false, CreateNoWindow = true, RedirectStandardOutput = true, RedirectStandardError = true };
                    using var p = Process.Start(psi);
                    if (p != null)
                    {
                        using var cts = CancellationTokenSource.CreateLinkedTokenSource(ct);
                        cts.CancelAfter(TimeSpan.FromSeconds(90));
                        await p.WaitForExitAsync(cts.Token);
                    }
                    File.SetLastWriteTimeUtc(YtExe, DateTime.UtcNow);
                }
                catch (OperationCanceledException) when (!ct.IsCancellationRequested) { }
                catch (Exception) { if (ct.IsCancellationRequested) throw; }
            }
            if (!File.Exists(FfExe))
            {
                Note(j, "Getting ffmpeg (first time only, about 100 MB)...");
                var zip = Path.Combine(ToolsDir, "ffmpeg.zip");
                await Download("https://github.com/yt-dlp/FFmpeg-Builds/releases/download/latest/ffmpeg-master-latest-win64-gpl.zip", zip, ct);
                using (var z = ZipFile.OpenRead(zip))
                {
                    foreach (var e in z.Entries)
                    {
                        var n = e.Name.ToLowerInvariant();
                        if (n is "ffmpeg.exe" or "ffprobe.exe") e.ExtractToFile(Path.Combine(ToolsDir, n), true);
                    }
                }
                try { File.Delete(zip); } catch { }
            }
        }
        finally { ToolLock.Release(); }
    }

    private static string HostOf(string u) { try { return new Uri(u).Host; } catch { return u; } }

    private static string? CookieFile(string page, string? header)
    {
        if (string.IsNullOrWhiteSpace(header)) return null;
        try
        {
            var host = HostOf(page);
            if (host.StartsWith("m.")) host = host[2..];
            if (host.StartsWith("mobile.")) host = host[7..];
            var f = Path.Combine(Path.GetTempPath(), "shadow_cookies_" + Regex.Replace(host, "[^A-Za-z0-9.]", "_") + ".txt");
            var sb = new StringBuilder("# Netscape HTTP Cookie File\n");
            foreach (var part in header.Split(';'))
            {
                var kv = part.Trim();
                var i = kv.IndexOf('=');
                if (i <= 0) continue;
                sb.Append($".{host}\tTRUE\t/\tTRUE\t2147483647\t{kv[..i]}\t{kv[(i + 1)..]}\n");
            }
            File.WriteAllText(f, sb.ToString());
            return f;
        }
        catch { return null; }
    }

    private static string? Classify(string msg)
    {
        var m = msg.ToLowerInvariant();
        var line = msg.Split('\n').LastOrDefault(l => l.Contains("ERROR", StringComparison.OrdinalIgnoreCase));
        var shortMsg = line == null ? msg.Trim() : line[(line.IndexOf("ERROR:", StringComparison.OrdinalIgnoreCase) + 6)..].Trim();
        var sc = shortMsg.IndexOf("; please report", StringComparison.Ordinal);
        if (sc > 0) shortMsg = shortMsg[..sc];
        if (shortMsg.Length > 220) shortMsg = shortMsg[..220] + "...";
        if (m.Contains("unable to download webpage") && (m.Contains("http error 403") || m.Contains("forbidden")))
            return "The site refused the downloader (403). The page may need the browser's login or only works on the phone that opened it.";
        if (m.Contains("unsupported url")) return "No downloadable video was found on this page.";
        if (m.Contains("login required") || m.Contains("sign in") || m.Contains("log in") || m.Contains("private video") || m.Contains("requiring login") || m.Contains("rate-limit reached"))
            return "This needs a login. Log in to the site in Shadow Browser (keep 'Use my login' ON) and start the download again.";
        if (m.Contains("video unavailable") || m.Contains("not available") || m.Contains("has been removed") || m.Contains("no video formats") || m.Contains("requested format is not available"))
            return shortMsg;
        if (m.Contains("unable to extract")) return shortMsg + " (the site may have changed, the downloader updates itself every few days)";
        return null;
    }

    private static readonly Regex Pct = new(@"\[download\]\s+([\d.]+)%\s+of\s+~?\s*([\d.]+)\s*([KMGT]?i?B)(?:\s+at\s+~?\s*([\d.]+)\s*([KMGT]?i?B)/s)?", RegexOptions.Compiled);

    private static long Bytes(string v, string u)
    {
        if (!double.TryParse(v, System.Globalization.NumberStyles.Float, System.Globalization.CultureInfo.InvariantCulture, out var n)) return 0;
        var mult = char.ToUpperInvariant(u[0]) switch { 'K' => 1024.0, 'M' => 1048576.0, 'G' => 1073741824.0, 'T' => 1099511627776.0, _ => 1.0 };
        return (long)(n * mult);
    }

    public static async Task Run(DlJob j, CancellationToken ct)
    {
        string dir;
        try { dir = PcServer.ToWin(j.Dir); }
        catch (Exception) { throw new RemoteDl.Permanent("This folder is not allowed"); }
        try { Directory.CreateDirectory(dir); }
        catch (Exception e) { throw new RemoteDl.Permanent("Cannot write to " + dir + ": " + e.Message); }
        try { await EnsureTools(j, ct); }
        catch (OperationCanceledException) { throw; }
        catch (Exception e) { throw new IOException("Could not get the video downloader: " + e.Message); }
        Note(j, null);

        var work = Path.Combine(dir, $".shadow-{j.Id}.work");
        Directory.CreateDirectory(work);
        var page = j.Headers.GetValueOrDefault("Cookie-Page", j.Url);
        var host = HostOf(page).ToLowerInvariant();
        var youtube = host.Contains("youtube.") || host.Contains("youtu.be");

        Exception? last = null;
        foreach (var noUa in new[] { false, true })
        {
            if (noUa && youtube) break;
            ct.ThrowIfCancellationRequested();
            var psi = new ProcessStartInfo(YtExe)
            {
                UseShellExecute = false, CreateNoWindow = true, RedirectStandardOutput = true, RedirectStandardError = true,
                StandardOutputEncoding = Encoding.UTF8, StandardErrorEncoding = Encoding.UTF8, WorkingDirectory = work,
            };
            void A(params string[] a) { foreach (var x in a) psi.ArgumentList.Add(x); }
            A("--no-colors", "--no-playlist", "--newline", "--no-mtime", "--windows-filenames", "--retries", "10", "--fragment-retries", "10",
              "--socket-timeout", "30", "-N", "4", "--ffmpeg-location", ToolsDir, "-o", Path.Combine(work, "%(title).100s [%(id)s].%(ext)s"));
            var ba = j.Alang.Length > 0 ? $"ba[language={j.Alang}]/ba" : "ba";
            if (j.Fmt == "audio") A("-f", ba + "/b", "-x", "--audio-format", "mp3", "--audio-quality", "0");
            else if (j.Fmt.StartsWith("h:"))
            {
                var h = int.TryParse(j.Fmt[2..], out var hh) ? hh : 720;
                A("-f", $"bv*[height<={h}]+{ba}/b[height<={h}]/b", "-S", "res,vcodec:h264,acodec:m4a", "--merge-output-format", "mp4");
            }
            else A("-f", $"bv*+{ba}/b", "-S", "res,vcodec:h264,acodec:m4a", "--merge-output-format", "mp4");
            if (j.Subs.Length > 0) A("--write-subs", "--write-auto-subs", "--sub-langs", j.Subs, "--convert-subs", "srt");
            if (j.Headers.TryGetValue("Referer", out var rf)) A("--referer", rf);
            var cf = CookieFile(page, j.Headers.GetValueOrDefault("Cookie"));
            if (cf != null) A("--cookies", cf);
            if (!noUa && !youtube && j.Headers.TryGetValue("User-Agent", out var ua)) A("--user-agent", ua);
            A(j.Url);

            var log = new StringBuilder();
            using var p = new Process { StartInfo = psi };
            p.Start();
            using var reg = ct.Register(() => { try { p.Kill(true); } catch { } });
            var lastSave = DateTime.MinValue;
            void OnLine(string? line)
            {
                if (line == null) return;
                lock (log) { if (log.Length < 20000) log.AppendLine(line); }
                var m = Pct.Match(line);
                if (m.Success && double.TryParse(m.Groups[1].Value, System.Globalization.NumberStyles.Float, System.Globalization.CultureInfo.InvariantCulture, out var pc))
                {
                    var size = Bytes(m.Groups[2].Value, m.Groups[3].Value);
                    var sp = m.Groups[4].Success ? Bytes(m.Groups[4].Value, m.Groups[5].Value) : 0;
                    RemoteDl.Mutate(() => { j.Total = size; j.Done = (long)(size * pc / 100.0); j.Speed = sp; j.Note = null; });
                    if ((DateTime.UtcNow - lastSave).TotalSeconds >= 2) { lastSave = DateTime.UtcNow; RemoteDl.Save(false); }
                }
                else if (line.Contains("[Merger]") || line.Contains("[ExtractAudio]") || line.Contains("[VideoConvertor]") || line.Contains("[Fixup"))
                    Note(j, "Merging...");
            }
            p.OutputDataReceived += (_, e) => OnLine(e.Data);
            p.ErrorDataReceived += (_, e) => OnLine(e.Data);
            p.BeginOutputReadLine();
            p.BeginErrorReadLine();
            await p.WaitForExitAsync(CancellationToken.None);
            ct.ThrowIfCancellationRequested();
            if (p.ExitCode == 0) { last = null; break; }
            string text;
            lock (log) text = log.ToString();
            last = new IOException(text);
            var lower = text.ToLowerInvariant();
            if (!(lower.Contains("unable to download webpage") && (lower.Contains("http error 403") || lower.Contains("forbidden")))) break;
        }
        if (last != null)
        {
            var msg = last.Message;
            var perm = Classify(msg);
            if (perm != null) throw new RemoteDl.Permanent(perm);
            var tail = msg.Split('\n').Select(l => l.Trim()).LastOrDefault(l => l.Length > 0) ?? "The downloader failed";
            throw new IOException(tail);
        }

        var outs = Directory.GetFiles(work).Where(f =>
        {
            var n = Path.GetFileName(f);
            return new FileInfo(f).Length > 0 && !n.EndsWith(".part") && !n.EndsWith(".ytdl") && !n.EndsWith(".temp") && !n.EndsWith(".tmp")
                && !n.EndsWith(".txt") && !Regex.IsMatch(n, @"\.f\d+\.");
        }).OrderBy(f => f).ToList();
        if (outs.Count == 0) throw new RemoteDl.Permanent("The downloader did not produce a file for this link.");
        var saved = new List<string>();
        foreach (var f in outs)
        {
            var clean = Regex.Replace(Path.GetFileName(f), @" \[[^\]]+\](\.[A-Za-z0-9]+)$", "$1");
            var dst = Path.Combine(dir, clean);
            var i = 1;
            while (File.Exists(dst))
            {
                dst = Path.Combine(dir, Path.GetFileNameWithoutExtension(clean) + $" ({i})" + Path.GetExtension(clean));
                i++;
            }
            File.Move(f, dst);
            saved.Add(dst);
        }
        try { Directory.Delete(work, true); } catch { }
        var total = saved.Sum(f => new FileInfo(f).Length);
        RemoteDl.Mutate(() =>
        {
            j.St = "done"; j.Done = total; j.Total = total; j.Speed = 0; j.Path = "/" + saved[0].Replace('\\', '/'); j.Note = null; j.Err = null;
        });
        RemoteDl.Save(true);
    }
}
