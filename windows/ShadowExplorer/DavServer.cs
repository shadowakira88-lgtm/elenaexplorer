using System.Net;
using System.Security;
using System.Text;

namespace ShadowExplorer;

/// <summary>
/// A tiny WebDAV server on this PC (127.0.0.1 only). Windows Explorer opens it like a normal network folder,
/// and every request is forwarded to the paired phone. Layout:  /Phone name/Storage name/folders/files
/// </summary>
public sealed class DavServer
{
    // Windows asks for every file's details one by one after listing a folder. Remembering what the
    // phone just told us for a few seconds saves most of those round trips to the phone.
    private static readonly System.Collections.Concurrent.ConcurrentDictionary<string, (DateTime at, Entry e)> _statCache = new();
    private static string CacheKey(PhoneClient c, string path) => c.Peer.Id + "|" + path;
    private static void ForgetCache() => _statCache.Clear();

    private HttpListener? _l;
    private readonly Dictionary<string, PhoneClient> _clients = new();
    private readonly object _lock = new();
    public int Port { get; private set; }

    public bool Start()
    {
        for (var p = 18742; p < 18762; p++)
        {
            var l = new HttpListener();
            l.Prefixes.Add($"http://localhost:{p}/");
            l.Prefixes.Add($"http://127.0.0.1:{p}/");
            try
            {
                l.Start();
                _l = l;
                Port = p;
                _ = Task.Run(Loop);
                return true;
            }
            catch
            {
                try { l.Close(); } catch { }
            }
        }
        return false;
    }

    public void Stop()
    {
        try { _l?.Stop(); } catch { }
    }

    private async Task Loop()
    {
        while (_l is { IsListening: true })
        {
            HttpListenerContext c;
            try { c = await _l.GetContextAsync(); }
            catch { break; }
            _ = Task.Run(() => Handle(c));
        }
    }

    // ------------------------------------------------------------ devices

    private static string Clean(string s)
    {
        var bad = Path.GetInvalidFileNameChars();
        var t = new string(s.Select(ch => bad.Contains(ch) ? '_' : ch).ToArray()).Trim().TrimEnd('.');
        return t.Length == 0 ? "Phone" : t;
    }

    /// <summary>Folder name of a phone (its name, made unique if two phones share a name).</summary>
    public static string DeviceName(Peer p, List<Peer> all)
    {
        var n = Clean(p.Name);
        var firstSame = all.First(x => Clean(x.Name).Equals(n, StringComparison.OrdinalIgnoreCase));
        return firstSame.Id == p.Id ? n : n + " (" + p.Id.Substring(0, Math.Min(4, p.Id.Length)) + ")";
    }

    private PhoneClient Client(Peer p)
    {
        lock (_lock)
        {
            var key = p.Id + "|" + p.Fp + "|" + p.Token;
            if (!_clients.TryGetValue(key, out var c))
            {
                c = new PhoneClient(p);
                _clients[key] = c;
            }
            return c;
        }
    }

    public PhoneClient ClientFor(Peer p) => Client(p);

    // ------------------------------------------------------------ resolving a URL to something on a phone

    private sealed class Res
    {
        public string[] Segs = Array.Empty<string>();
        public bool IsRoot;
        public PhoneClient? C;
        public string? Path; // path on the phone; null for the PC root and a phone's top folder
        public bool IsDir;
        public long Size;
        public long MTime;
        public string Name = "";
    }

    private static string JoinPhone(string a, string b) => a.EndsWith("/") ? a + b : a + "/" + b;

    private async Task<(PhoneClient c, string path)?> PhonePath(string[] segs, CancellationToken ct)
    {
        if (segs.Length < 2) return null;
        var peers = PeerStore.Load();
        var peer = peers.FirstOrDefault(p => DeviceName(p, peers).Equals(segs[0], StringComparison.OrdinalIgnoreCase));
        if (peer == null) return null;
        var c = Client(peer);
        var info = await c.Info(false, ct);
        var root = info.Roots.FirstOrDefault(r => Clean(r.Label).Equals(segs[1], StringComparison.OrdinalIgnoreCase));
        if (root == null) return null;
        var path = root.Path;
        for (var i = 2; i < segs.Length; i++) path = JoinPhone(path, segs[i]);
        return (c, path);
    }

    private async Task<Res?> Resolve(string[] segs, CancellationToken ct)
    {
        var r = new Res { Segs = segs, Name = segs.Length > 0 ? segs[^1] : "" };
        if (segs.Length == 0)
        {
            r.IsRoot = true;
            r.IsDir = true;
            return r;
        }
        var peers = PeerStore.Load();
        var peer = peers.FirstOrDefault(p => DeviceName(p, peers).Equals(segs[0], StringComparison.OrdinalIgnoreCase));
        if (peer == null) return null;
        r.C = Client(peer);
        if (segs.Length == 1)
        {
            r.IsDir = true;
            return r;
        }
        var pp = await PhonePath(segs, ct);
        if (pp == null) return null;
        r.Path = pp.Value.path;
        if (segs.Length == 2)
        {
            r.IsDir = true;
            return r;
        }
        Entry? st = null;
        if (_statCache.TryGetValue(CacheKey(pp.Value.c, pp.Value.path), out var hit) && (DateTime.UtcNow - hit.at).TotalSeconds < 6)
            st = hit.e;
        else
            st = await pp.Value.c.Stat(pp.Value.path, ct);
        if (st == null) return null;
        r.IsDir = st.IsDir;
        r.Size = st.Size;
        r.MTime = st.MTime;
        return r;
    }

    // ------------------------------------------------------------ HTTP

    private static string[] Segs(Uri u) =>
        u.AbsolutePath.Split('/', StringSplitOptions.RemoveEmptyEntries).Select(Uri.UnescapeDataString).ToArray();

    private static string Href(IEnumerable<string> segs, bool dir)
    {
        var s = "/" + string.Join("/", segs.Select(Uri.EscapeDataString));
        if (dir && !s.EndsWith("/")) s += "/";
        return s;
    }

    private static string Esc(string s) => SecurityElement.Escape(s) ?? "";

    private static string Mime(string name) => Path.GetExtension(name).ToLowerInvariant() switch
    {
        ".jpg" or ".jpeg" => "image/jpeg",
        ".png" => "image/png",
        ".gif" => "image/gif",
        ".webp" => "image/webp",
        ".mp4" or ".m4v" => "video/mp4",
        ".mkv" => "video/x-matroska",
        ".webm" => "video/webm",
        ".mp3" => "audio/mpeg",
        ".txt" => "text/plain",
        ".pdf" => "application/pdf",
        _ => "application/octet-stream",
    };

    private static DateTimeOffset When(long ms) =>
        ms > 0 ? DateTimeOffset.FromUnixTimeMilliseconds(ms) : DateTimeOffset.UtcNow;

    private static void PropEntry(StringBuilder sb, string href, string name, bool dir, long size, long mtime)
    {
        var t = When(mtime);
        sb.Append("<D:response><D:href>").Append(href).Append("</D:href><D:propstat><D:prop>");
        sb.Append("<D:displayname>").Append(Esc(name)).Append("</D:displayname>");
        sb.Append("<D:creationdate>").Append(t.UtcDateTime.ToString("yyyy-MM-ddTHH:mm:ssZ")).Append("</D:creationdate>");
        sb.Append("<D:getlastmodified>").Append(t.UtcDateTime.ToString("R")).Append("</D:getlastmodified>");
        if (dir)
        {
            sb.Append("<D:resourcetype><D:collection/></D:resourcetype>");
        }
        else
        {
            sb.Append("<D:resourcetype/>");
            sb.Append("<D:getcontentlength>").Append(size).Append("</D:getcontentlength>");
            sb.Append("<D:getcontenttype>").Append(Mime(name)).Append("</D:getcontenttype>");
        }
        sb.Append("</D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>");
    }

    private static async Task Reply(HttpListenerResponse r, int code, string? body = null, string ctype = "text/xml; charset=utf-8")
    {
        r.StatusCode = code;
        if (body == null)
        {
            r.ContentLength64 = 0;
        }
        else
        {
            var b = Encoding.UTF8.GetBytes(body);
            r.ContentType = ctype;
            r.ContentLength64 = b.Length;
            await r.OutputStream.WriteAsync(b);
        }
        r.Close();
    }

    private async Task Handle(HttpListenerContext ctx)
    {
        var req = ctx.Request;
        var res = ctx.Response;
        res.Headers["DAV"] = "1,2";
        res.Headers["MS-Author-Via"] = "DAV";
        try
        {
            var segs = Segs(req.Url!);
            var ct = CancellationToken.None;
            switch (req.HttpMethod.ToUpperInvariant())
            {
                case "OPTIONS":
                    res.Headers["Allow"] = "OPTIONS, GET, HEAD, PUT, DELETE, PROPFIND, PROPPATCH, MKCOL, MOVE, COPY, LOCK, UNLOCK";
                    await Reply(res, 200);
                    break;
                case "PROPFIND":
                    await PropFind(req, res, segs, ct);
                    break;
                case "PROPPATCH":
                {
                    var href = Href(segs, false);
                    await Reply(res, 207, "<?xml version=\"1.0\" encoding=\"utf-8\"?><D:multistatus xmlns:D=\"DAV:\"><D:response><D:href>" + href +
                        "</D:href><D:propstat><D:prop/><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response></D:multistatus>");
                    break;
                }
                case "GET":
                case "HEAD":
                    await GetFile(req, res, segs, req.HttpMethod.ToUpperInvariant() == "HEAD", ct);
                    break;
                case "PUT":
                    ForgetCache();
                    await PutFile(req, res, segs, ct);
                    break;
                case "MKCOL":
                {
                    ForgetCache();
                    var pp = await PhonePath(segs, ct);
                    if (pp == null) { await Reply(res, 403); break; }
                    await pp.Value.c.Mkdir(pp.Value.path, ct);
                    await Reply(res, 201);
                    break;
                }
                case "DELETE":
                {
                    ForgetCache();
                    var pp = await PhonePath(segs, ct);
                    if (pp == null) { await Reply(res, segs.Length <= 2 ? 403 : 404); break; }
                    if (segs.Length == 2) { await Reply(res, 403); break; }
                    await pp.Value.c.Delete(pp.Value.path, ct);
                    await Reply(res, 204);
                    break;
                }
                case "MOVE":
                case "COPY":
                    ForgetCache();
                    await MoveCopy(req, res, segs, req.HttpMethod.ToUpperInvariant() == "MOVE", ct);
                    break;
                case "LOCK":
                {
                    var token = "opaquelocktoken:" + Guid.NewGuid();
                    res.Headers["Lock-Token"] = "<" + token + ">";
                    await Reply(res, 200, "<?xml version=\"1.0\" encoding=\"utf-8\"?><D:prop xmlns:D=\"DAV:\"><D:lockdiscovery><D:activelock>" +
                        "<D:locktype><D:write/></D:locktype><D:lockscope><D:exclusive/></D:lockscope><D:depth>infinity</D:depth>" +
                        "<D:owner>Shadow Explorer</D:owner><D:timeout>Second-3600</D:timeout><D:locktoken><D:href>" + token +
                        "</D:href></D:locktoken></D:activelock></D:lockdiscovery></D:prop>");
                    break;
                }
                case "UNLOCK":
                    await Reply(res, 204);
                    break;
                default:
                    await Reply(res, 405);
                    break;
            }
        }
        catch (PhoneException e)
        {
            try { await Reply(res, Status(e), e.Message, "text/plain; charset=utf-8"); } catch { }
        }
        catch
        {
            try { res.Abort(); } catch { }
        }
    }

    private static int Status(PhoneException e) => e.Status switch
    {
        404 => 404,
        401 or 403 => 403,
        409 => 409,
        0 => 503,
        _ => 502,
    };

    private async Task PropFind(HttpListenerRequest req, HttpListenerResponse res, string[] segs, CancellationToken ct)
    {
        var depth = req.Headers["Depth"] ?? "1";
        var self = await Resolve(segs, ct);
        if (self == null) { await Reply(res, 404); return; }
        var sb = new StringBuilder("<?xml version=\"1.0\" encoding=\"utf-8\"?><D:multistatus xmlns:D=\"DAV:\">");
        PropEntry(sb, Href(segs, self.IsDir), self.Name.Length == 0 ? "Shadow Explorer" : self.Name, self.IsDir, self.Size, self.MTime);
        if (self.IsDir && depth != "0")
        {
            if (self.IsRoot)
            {
                var peers = PeerStore.Load();
                foreach (var p in peers)
                {
                    var n = DeviceName(p, peers);
                    PropEntry(sb, Href(new[] { n }, true), n, true, 0, 0);
                }
            }
            else if (segs.Length == 1)
            {
                var info = await self.C!.Info(false, ct);
                foreach (var r in info.Roots)
                {
                    var n = Clean(r.Label);
                    PropEntry(sb, Href(new[] { segs[0], n }, true), n, true, 0, 0);
                }
            }
            else
            {
                var list = await self.C!.List(self.Path!, ct);
                var now = DateTime.UtcNow;
                foreach (var e in list) _statCache[CacheKey(self.C!, JoinPhone(self.Path!, e.Name))] = (now, e);
                foreach (var e in list)
                    PropEntry(sb, Href(segs.Append(e.Name), e.IsDir), e.Name, e.IsDir, e.Size, e.MTime);
            }
        }
        sb.Append("</D:multistatus>");
        await Reply(res, 207, sb.ToString());
    }

    private async Task GetFile(HttpListenerRequest req, HttpListenerResponse res, string[] segs, bool head, CancellationToken ct)
    {
        var r = await Resolve(segs, ct);
        if (r == null || r.IsDir || r.Path == null) { await Reply(res, 404); return; }
        res.Headers["Accept-Ranges"] = "bytes";
        res.ContentType = Mime(r.Name);
        res.Headers["Last-Modified"] = When(r.MTime).UtcDateTime.ToString("R");
        if (head)
        {
            res.StatusCode = 200;
            res.ContentLength64 = r.Size;
            res.Close();
            return;
        }
        using var resp = await r.C!.Get(r.Path, req.Headers["Range"], ct);
        res.StatusCode = (int)resp.StatusCode;
        var len = resp.Content.Headers.ContentLength;
        if (resp.Content.Headers.ContentRange != null) res.Headers["Content-Range"] = resp.Content.Headers.ContentRange.ToString();
        if (len != null) res.ContentLength64 = len.Value;
        try
        {
            await using var s = await resp.Content.ReadAsStreamAsync(ct);
            await s.CopyToAsync(res.OutputStream, 128 * 1024, ct);
            res.Close();
        }
        catch
        {
            res.Abort();
        }
    }

    private async Task PutFile(HttpListenerRequest req, HttpListenerResponse res, string[] segs, CancellationToken ct)
    {
        var pp = await PhonePath(segs, ct);
        if (pp == null || segs.Length < 3) { await Reply(res, 403); return; }
        var mtime = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        if (req.ContentLength64 >= 0)
        {
            await pp.Value.c.Put(pp.Value.path, req.InputStream, req.ContentLength64, mtime, ct);
        }
        else
        {
            // no length given (chunked upload): keep it in a temp file first, the phone needs the size
            var tmp = Path.GetTempFileName();
            try
            {
                await using (var f = File.Create(tmp)) await req.InputStream.CopyToAsync(f, ct);
                await using var rf = File.OpenRead(tmp);
                await pp.Value.c.Put(pp.Value.path, rf, rf.Length, mtime, ct);
            }
            finally
            {
                try { File.Delete(tmp); } catch { }
            }
        }
        await Reply(res, 201);
    }

    private async Task MoveCopy(HttpListenerRequest req, HttpListenerResponse res, string[] segs, bool move, CancellationToken ct)
    {
        var dh = req.Headers["Destination"];
        if (string.IsNullOrEmpty(dh)) { await Reply(res, 400); return; }
        var du = Uri.TryCreate(dh, UriKind.Absolute, out var abs) ? abs : new Uri(new Uri("http://localhost/"), dh);
        var dsegs = Segs(du);
        var from = await PhonePath(segs, ct);
        var to = await PhonePath(dsegs, ct);
        if (from == null || to == null || segs.Length < 3 || dsegs.Length < 3 ||
            from.Value.c.Peer.Id != to.Value.c.Peer.Id)
        {
            // folders of the PC root / a phone's top level, or between two different phones
            await Reply(res, 502);
            return;
        }
        var overwrite = !string.Equals(req.Headers["Overwrite"], "F", StringComparison.OrdinalIgnoreCase);
        var existing = await to.Value.c.Stat(to.Value.path, ct);
        if (existing != null)
        {
            if (!overwrite) { await Reply(res, 412); return; }
            await to.Value.c.Delete(to.Value.path, ct);
        }
        if (move) await from.Value.c.Rename(from.Value.path, to.Value.path, ct);
        else await from.Value.c.Copy(from.Value.path, to.Value.path, ct);
        await Reply(res, existing != null ? 204 : 201);
    }
}
