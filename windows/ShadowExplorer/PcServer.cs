using System.Diagnostics;
using System.Drawing;
using System.Drawing.Imaging;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Security;
using System.Net.Sockets;
using System.Security.Authentication;
using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;
using Microsoft.Win32;

namespace ShadowExplorer;

/// <summary>This PC's identity as a pairable device (same fields the phones use).</summary>
public sealed class PcIdentity
{
    public string Id { get; set; } = Guid.NewGuid().ToString("N");
    public string Name { get; set; } = Environment.MachineName;
    public string Token { get; set; } = "";
    public string PfxBase64 { get; set; } = "";
    public int Port { get; set; } = 8443;
    public bool ReadOnly { get; set; }
    /// <summary>Paired devices may see and control this PC's screen (off until the owner switches it on in Settings).</summary>
    public bool RemoteControl { get; set; }
    /// <summary>A paired device may tell this PC about ANOTHER paired device, so both list each other.</summary>
    public bool AllowIntro { get; set; } = true;
    /// <summary>Drives and folders that paired devices cannot see (this PC still shows them). Windows paths, lower case.</summary>
    public List<string> HiddenShare { get; set; } = new();
    public bool WanPublish { get; set; }
    public int WanPort { get; set; }
    public string WanSecret { get; set; } = "";

    private static readonly string FilePath = Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), "ShadowExplorer", "pc.json");

    public static PcIdentity LoadOrCreate()
    {
        try
        {
            if (File.Exists(FilePath))
            {
                var x = JsonSerializer.Deserialize<PcIdentity>(File.ReadAllText(FilePath));
                if (x != null && x.Token.Length > 0 && x.PfxBase64.Length > 0)
                {
                    if (x.WanSecret.Length == 0)
                    {
                        x.WanSecret = Convert.ToHexString(RandomNumberGenerator.GetBytes(24)).ToLowerInvariant();
                        x.Save();
                    }
                    return x;
                }
            }
        }
        catch { }
        var n = new PcIdentity();
        n.WanSecret = Convert.ToHexString(RandomNumberGenerator.GetBytes(24)).ToLowerInvariant();
        n.Token = Convert.ToHexString(RandomNumberGenerator.GetBytes(24)).ToLowerInvariant();
        using var key = ECDsa.Create(ECCurve.NamedCurves.nistP256);
        var req = new CertificateRequest("CN=Shadow Explorer PC", key, HashAlgorithmName.SHA256);
        using var cert = req.CreateSelfSigned(DateTimeOffset.UtcNow.AddDays(-1), DateTimeOffset.UtcNow.AddYears(30));
        n.PfxBase64 = Convert.ToBase64String(cert.Export(X509ContentType.Pfx, "elx"));
        n.Save();
        return n;
    }

    public void Save()
    {
        Directory.CreateDirectory(Path.GetDirectoryName(FilePath)!);
        File.WriteAllText(FilePath, JsonSerializer.Serialize(this, new JsonSerializerOptions { WriteIndented = true }));
    }

    public X509Certificate2 Cert() =>
        new(Convert.FromBase64String(PfxBase64), "elx", X509KeyStorageFlags.Exportable | X509KeyStorageFlags.PersistKeySet);

    public string Fingerprint()
    {
        using var c = Cert();
        return Convert.ToHexString(SHA256.HashData(c.RawData)).ToLowerInvariant();
    }

    public static List<string> LanAddresses()
    {
        var l = new List<string>();
        foreach (var ni in NetworkInterface.GetAllNetworkInterfaces())
        {
            if (ni.OperationalStatus != OperationalStatus.Up) continue;
            if (ni.NetworkInterfaceType is NetworkInterfaceType.Loopback or NetworkInterfaceType.Tunnel) continue;
            var d = ni.Description.ToLowerInvariant();
            if (d.Contains("virtual") || d.Contains("vmware") || d.Contains("vbox") || d.Contains("hyper-v") || d.Contains("wsl")) continue;
            foreach (var u in ni.GetIPProperties().UnicastAddresses)
            {
                if (u.Address.AddressFamily != AddressFamily.InterNetwork) continue;
                var s = u.Address.ToString();
                if (s.StartsWith("169.254.")) continue;
                l.Add(s);
            }
        }
        return l;
    }

    /// <summary>The "ELX1-..." pairing code a phone scans or pastes.</summary>
    public string MakeCode()
    {
        var o = new JsonObject
        {
            ["v"] = 1,
            ["id"] = Id,
            ["n"] = Name,
            ["t"] = Token,
            ["f"] = Fingerprint(),
            ["a"] = new JsonArray(LanAddresses().Select(a => (JsonNode?)JsonValue.Create($"{a}:{Port}")).ToArray()),
        };
        var b64 = Convert.ToBase64String(Encoding.UTF8.GetBytes(o.ToJsonString()))
            .TrimEnd('=').Replace('+', '-').Replace('/', '_');
        return "ELX1-" + b64;
    }
}

/// <summary>HTTPS file server speaking the same /api protocol as the phones, so phones can browse this PC.</summary>
public sealed class PcServer
{
    private readonly PcIdentity _id;
    private TcpListener? _l;
    private X509Certificate2? _cert;
    private volatile bool _run;
    public string? Error { get; private set; }
    public int Clients;

    /// <summary>Asks the person at this PC (file name, app id) whether a received installer may run. Set by the main window.</summary>
    public Func<string, string, Task<bool>>? ConfirmInstall { get; set; }

    /// <summary>Called after the exe of this program was replaced by a received one: the program must quit so the swap can finish.</summary>
    public Action? ExitRequested { get; set; }

    /// <summary>Raised after a device was added by another device, so the window can refresh its list.</summary>
    public Action? PeersChanged { get; set; }

    public PcServer(PcIdentity id) => _id = id;

    private sealed class SrvEx(string m, int status) : Exception(m)
    {
        public int Status { get; } = status;
    }

    private sealed class Req
    {
        public string Method = "", Path = "";
        public Dictionary<string, string> Q = new();
        public Dictionary<string, string> H = new();
    }

    public bool Start()
    {
        try
        {
            _cert = _id.Cert();
            _l = new TcpListener(IPAddress.Any, _id.Port);
            _l.Server.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.ReuseAddress, true);
            _l.Start(64);
            _run = true;
            Error = null;
            _ = Task.Run(AcceptLoop);
            return true;
        }
        catch (Exception e)
        {
            Error = e.Message;
            return false;
        }
    }

    public void Stop()
    {
        _run = false;
        try { _l?.Stop(); } catch { }
    }

    private async Task AcceptLoop()
    {
        while (_run)
        {
            TcpClient c;
            try { c = await _l!.AcceptTcpClientAsync(); }
            catch { if (!_run) break; await Task.Delay(50); continue; }
            _ = Task.Run(() => Serve(c));
        }
    }

    private async Task Serve(TcpClient c)
    {
        Interlocked.Increment(ref Clients);
        try
        {
            c.NoDelay = true;
            c.ReceiveTimeout = c.SendTimeout = 60_000;
            using var ssl = new SslStream(c.GetStream(), false);
            using var cts = new CancellationTokenSource(TimeSpan.FromSeconds(15));
            await ssl.AuthenticateAsServerAsync(new SslServerAuthenticationOptions
            {
                ServerCertificate = _cert,
                ClientCertificateRequired = false,
                EnabledSslProtocols = SslProtocols.Tls12 | SslProtocols.Tls13,
            }, cts.Token);
            var inp = new BufferedStream(ssl, 65536);
            while (_run)
            {
                var req = await ReadRequest(inp);
                if (req == null) break;
                bool keep;
                try { keep = await Handle(req, inp, ssl); }
                catch { keep = false; }
                await ssl.FlushAsync();
                if (!keep) break;
            }
        }
        catch { }
        finally
        {
            try { c.Close(); } catch { }
            Interlocked.Decrement(ref Clients);
        }
    }

    private static async Task<string?> ReadLine(Stream s)
    {
        var sb = new StringBuilder();
        var one = new byte[1];
        while (true)
        {
            var n = await s.ReadAsync(one, 0, 1);
            if (n <= 0) return sb.Length == 0 ? null : sb.ToString();
            if (one[0] == '\n') break;
            if (one[0] != '\r') sb.Append((char)one[0]);
            if (sb.Length > 16384) throw new IOException("line too long");
        }
        return sb.ToString();
    }

    private static async Task<Req?> ReadRequest(Stream s)
    {
        var line = await ReadLine(s);
        if (line == null) return null;
        var parts = line.Split(' ');
        if (parts.Length < 2) return null;
        var target = parts[1];
        var qi = target.IndexOf('?');
        var r = new Req { Method = parts[0].ToUpperInvariant(), Path = qi < 0 ? target : target[..qi] };
        if (qi >= 0)
        {
            foreach (var kv in target[(qi + 1)..].Split('&', StringSplitOptions.RemoveEmptyEntries))
            {
                var e = kv.IndexOf('=');
                var k = e < 0 ? kv : kv[..e];
                var v = e < 0 ? "" : kv[(e + 1)..];
                r.Q[Uri.UnescapeDataString(k.Replace('+', ' '))] = Uri.UnescapeDataString(v.Replace('+', ' '));
            }
        }
        while (true)
        {
            var l = await ReadLine(s);
            if (l == null) return null;
            if (l.Length == 0) break;
            var c = l.IndexOf(':');
            if (c > 0) r.H[l[..c].Trim().ToLowerInvariant()] = l[(c + 1)..].Trim();
        }
        return r;
    }

    private static string StatusText(int c) => c switch
    {
        200 => "OK", 206 => "Partial Content", 400 => "Bad Request", 401 => "Unauthorized", 403 => "Forbidden",
        404 => "Not Found", 405 => "Method Not Allowed", 409 => "Conflict", 411 => "Length Required",
        416 => "Range Not Satisfiable", 429 => "Too Many Requests", _ => "Error",
    };

    private static async Task Send(Stream o, int code, string ctype, byte[] body)
    {
        var head = $"HTTP/1.1 {code} {StatusText(code)}\r\nContent-Type: {ctype}\r\nContent-Length: {body.Length}\r\nConnection: keep-alive\r\n\r\n";
        await o.WriteAsync(Encoding.ASCII.GetBytes(head));
        await o.WriteAsync(body);
    }

    private static Task SendJson(Stream o, int code, JsonNode j) =>
        Send(o, code, "application/json; charset=utf-8", Encoding.UTF8.GetBytes(j.ToJsonString()));

    private static JsonObject Err(string m) => new() { ["error"] = m };

    private static string Need(Req r, string k) =>
        r.Q.TryGetValue(k, out var v) ? v : throw new SrvEx("Missing parameter: " + k, 400);

    private void RcAllowed()
    {
        if (!_id.RemoteControl) throw new SrvEx("Remote control is switched off on this PC. Open Shadow Explorer on the PC > Settings > Allow remote control.", 409);
        if (_id.ReadOnly) throw new SrvEx("This PC is in read-only mode", 403);
    }

    private static double RcNum(Req r, string k) =>
        double.TryParse(Need(r, k), System.Globalization.NumberStyles.Float, System.Globalization.CultureInfo.InvariantCulture, out var v) ? v : throw new SrvEx("Bad number: " + k, 400);

    private void Writable()
    {
        if (_id.ReadOnly) throw new SrvEx("This PC is in read-only mode", 403);
    }

    /// <summary>"/C:/Users/me" -> "C:\Users\me". Only drive paths are valid.</summary>
    internal static string ToWin(string p)
    {
        p = p.Replace('\\', '/');
        if (p.Contains("/../") || p.EndsWith("/..")) throw new SrvEx("Bad path", 400);
        var t = p.TrimStart('/');
        if (t.Length < 2 || t[1] != ':' || !char.IsLetter(t[0])) throw new SrvEx("Not found", 404);
        var rest = t[2..].Trim('/');
        return char.ToUpperInvariant(t[0]) + ":\\" + rest.Replace('/', '\\');
    }

    private static string FromWin(string full)
    {
        var f = full.Replace('\\', '/');
        return "/" + f.TrimEnd('/');
    }

    private static JsonObject Entry(FileSystemInfo i)
    {
        var d = i is DirectoryInfo;
        return new JsonObject
        {
            ["n"] = i.Name,
            ["d"] = d,
            ["s"] = d ? 0L : ((FileInfo)i).Length,
            ["m"] = new DateTimeOffset(i.LastWriteTimeUtc).ToUnixTimeMilliseconds(),
        };
    }

    private readonly Dictionary<string, (int n, DateTime until)> _fails = new();

    private async Task<bool> Handle(Req req, Stream inp, SslStream o)
    {
        var ip = "?";
        var tok = req.H.GetValueOrDefault("x-token", "");
        var ok = CryptographicOperations.FixedTimeEquals(Encoding.UTF8.GetBytes(tok), Encoding.UTF8.GetBytes(_id.Token));
        if (!ok)
        {
            await Task.Delay(400);
            await SendJson(o, 401, Err("Bad token"));
            return false;
        }
        try
        {
            switch (req.Path)
            {
                case "/api/info":
                    await SendJson(o, 200, Info());
                    break;
                case "/api/list":
                {
                    var arr = new JsonArray();
                    var dir = new DirectoryInfo(ToWin(Need(req, "path")));
                    if (!dir.Exists) throw new SrvEx("Not found", 404);
                    foreach (var e in dir.EnumerateFileSystemInfos())
                    {
                        try
                        {
                            if ((e.Attributes & (FileAttributes.System | FileAttributes.Hidden)) == (FileAttributes.System | FileAttributes.Hidden)) continue;
                            if (e is DirectoryInfo && IsHiddenShare(e.FullName)) continue;
                            arr.Add(Entry(e));
                        }
                        catch { }
                    }
                    await SendJson(o, 200, new JsonObject { ["entries"] = arr });
                    break;
                }
                case "/api/hide":
                {
                    var key = HideKey(ToWin(Need(req, "path")));
                    lock (_id)
                    {
                        _id.HiddenShare.RemoveAll(x => x == key);
                        if (req.Q.GetValueOrDefault("on") != "0") _id.HiddenShare.Add(key);
                        _id.Save();
                    }
                    await SendJson(o, 200, new JsonObject { ["ok"] = true });
                    break;
                }
                case "/api/stat":
                {
                    var p = ToWin(Need(req, "path"));
                    FileSystemInfo i = Directory.Exists(p) ? new DirectoryInfo(p) : new FileInfo(p);
                    if (!i.Exists) throw new SrvEx("Not found", 404);
                    await SendJson(o, 200, Entry(i));
                    break;
                }
                case "/api/apps":
                    await SendJson(o, 200, Apps());
                    break;
                case "/api/install":
                    await Install(req, inp, o);
                    break;
                case "/api/install-status":
                    await SendJson(o, 200, new JsonObject { ["state"] = "idle", ["msg"] = "" });
                    break;
                case "/api/launch":
                    throw new SrvEx("Opening apps is not supported on a Windows PC", 404);
                case "/api/rc-info":
                {
                    var (sw, sh) = PcRc.ScreenSize();
                    await SendJson(o, 200, new JsonObject { ["active"] = _id.RemoteControl, ["input"] = _id.RemoteControl, ["w"] = sw, ["h"] = sh, ["platform"] = "windows", ["elevated"] = Admin.IsElevated,
                        ["displays"] = PcRc.DisplayCount, ["display"] = Math.Clamp(PcRc.Current, 0, PcRc.DisplayCount - 1),
                        ["names"] = new JsonArray(Enumerable.Range(0, PcRc.DisplayCount).Select(i => (JsonNode?)JsonValue.Create(PcRc.DisplayName(i))).ToArray()) });
                    break;
                }
                case "/api/rc-display":
                    RcAllowed();
                    PcRc.Current = Math.Clamp((int)RcNum(req, "i"), 0, PcRc.DisplayCount - 1);
                    await SendJson(o, 200, new JsonObject { ["ok"] = true });
                    break;
                case "/api/rc-request":
                    await SendJson(o, 200, new JsonObject { ["ok"] = true });
                    break;
                case "/api/rc-frame":
                {
                    RcAllowed();
                    var since = req.Q.TryGetValue("since", out var sv) && long.TryParse(sv, out var sl) ? sl : -1L;
                    var rw = req.Q.TryGetValue("w", out var wv) && int.TryParse(wv, out var wi) ? Math.Clamp(wi, 160, 2560) : 720;
                    var rq = req.Q.TryGetValue("q", out var qv) && int.TryParse(qv, out var qi) ? qi : 55;
                    var (seq, jpg) = await Task.Run(() => PcRc.Frame(rw, rq, since, !(req.Q.TryGetValue("cur", out var cv0) && cv0 == "0")));
                    if (jpg == null)
                    {
                        await o.WriteAsync(Encoding.ASCII.GetBytes($"HTTP/1.1 204 No Content\r\nX-Seq: {seq}\r\nContent-Length: 0\r\nConnection: keep-alive\r\n\r\n"));
                    }
                    else
                    {
                        await o.WriteAsync(Encoding.ASCII.GetBytes($"HTTP/1.1 200 OK\r\nContent-Type: image/jpeg\r\nX-Seq: {seq}\r\nContent-Length: {jpg.Length}\r\nConnection: keep-alive\r\n\r\n"));
                        await o.WriteAsync(jpg);
                    }
                    break;
                }
                case "/api/rc-tap":
                    RcAllowed();
                    PcRc.Tap(RcNum(req, "x"), RcNum(req, "y"), req.Q.TryGetValue("ms", out var tms) && long.TryParse(tms, out var tl) ? tl : 50);
                    await SendJson(o, 200, new JsonObject { ["ok"] = true });
                    break;
                case "/api/rc-swipe":
                    RcAllowed();
                    PcRc.Swipe(RcNum(req, "x1"), RcNum(req, "y1"), RcNum(req, "x2"), RcNum(req, "y2"), req.Q.TryGetValue("ms", out var sms) && long.TryParse(sms, out var sl2) ? sl2 : 300);
                    await SendJson(o, 200, new JsonObject { ["ok"] = true });
                    break;
                case "/api/rc-key":
                    RcAllowed();
                    try { PcRc.KeyName(Need(req, "k")); } catch (InvalidOperationException) { throw new SrvEx("Unknown key", 400); }
                    await SendJson(o, 200, new JsonObject { ["ok"] = true });
                    break;
                case "/api/rc-text":
                    RcAllowed();
                    PcRc.Text(Need(req, "t"));
                    await SendJson(o, 200, new JsonObject { ["ok"] = true });
                    break;
                case "/api/rc-move":
                    RcAllowed();
                    PcRc.Move(RcNum(req, "dx"), RcNum(req, "dy"));
                    await SendJson(o, 200, new JsonObject { ["ok"] = true });
                    break;
                case "/api/rc-scroll":
                    RcAllowed();
                    PcRc.Scroll((int)RcNum(req, "dx"), (int)RcNum(req, "dy"));
                    await SendJson(o, 200, new JsonObject { ["ok"] = true });
                    break;
                case "/api/rc-click":
                    RcAllowed();
                    try { PcRc.Click(Need(req, "b")); } catch (InvalidOperationException) { throw new SrvEx("Unknown button", 400); }
                    await SendJson(o, 200, new JsonObject { ["ok"] = true });
                    break;
                case "/api/rc-cursor":
                    RcAllowed();
                    PcRc.CursorOn = req.Q.GetValueOrDefault("on") != "0";
                    await SendJson(o, 200, new JsonObject { ["ok"] = true });
                    break;
                case "/api/rc-mouse":
                    RcAllowed();
                    try { PcRc.MouseAt(RcNum(req, "x"), RcNum(req, "y"), req.Q.GetValueOrDefault("a") ?? "move", req.Q.GetValueOrDefault("b") ?? "l"); }
                    catch (InvalidOperationException) { throw new SrvEx("Unknown action", 400); }
                    await SendJson(o, 200, new JsonObject { ["ok"] = true });
                    break;
                case "/api/rc-wheel":
                    RcAllowed();
                    PcRc.Wheel(req.Q.TryGetValue("v", out var wvs) && int.TryParse(wvs, out var wvv) ? wvv : 0, req.Q.TryGetValue("h", out var whs) && int.TryParse(whs, out var whv) ? whv : 0);
                    await SendJson(o, 200, new JsonObject { ["ok"] = true });
                    break;
                case "/api/rc-vkey":
                    RcAllowed();
                    try { PcRc.VKey((uint)RcNum(req, "vk"), req.Q.TryGetValue("sc", out var scs) && uint.TryParse(scs, out var scv) ? scv : 0, req.Q.GetValueOrDefault("ext") == "1", req.Q.GetValueOrDefault("a") == "up"); }
                    catch (InvalidOperationException) { throw new SrvEx("Unknown key", 400); }
                    await SendJson(o, 200, new JsonObject { ["ok"] = true });
                    break;
                case "/api/rc-dpad":
                    RcAllowed();
                    try { PcRc.Dpad(Need(req, "k")); } catch (InvalidOperationException) { throw new SrvEx("Unknown key", 400); }
                    await SendJson(o, 200, new JsonObject { ["ok"] = true });
                    break;
                case "/api/rc-stop":
                    await SendJson(o, 200, new JsonObject { ["ok"] = true });
                    break;
                case "/api/get":
                    await SendFile(req, o);
                    break;
                case "/api/pair":
                {
                    if (req.Method != "POST") throw new SrvEx("Use POST", 405);
                    if (!long.TryParse(req.H.GetValueOrDefault("content-length"), out var plen)) throw new SrvEx("Length required", 411);
                    if (plen > 64 * 1024) throw new SrvEx("Request too large", 400);
                    var pb = new byte[plen];
                    var pgot = 0;
                    while (pgot < plen)
                    {
                        var n = await inp.ReadAsync(pb, pgot, (int)(plen - pgot));
                        if (n <= 0) throw new IOException("Request interrupted");
                        pgot += n;
                    }
                    JsonObject pj;
                    try { pj = JsonNode.Parse(Encoding.UTF8.GetString(pb)) as JsonObject ?? throw new SrvEx("Bad request", 400); }
                    catch (JsonException) { throw new SrvEx("Bad request", 400); }
                    var pid = pj["id"]?.GetValue<string>() ?? "";
                    var ptok = pj["t"]?.GetValue<string>() ?? "";
                    var pfp = (pj["f"]?.GetValue<string>() ?? "").ToLowerInvariant();
                    if (pid.Length == 0 || ptok.Length == 0 || pfp.Length != 64) throw new SrvEx("That is not valid", 400);
                    if (pid == _id.Id) throw new SrvEx("That is this PC", 400);
                    var caller = req.H.GetValueOrDefault("x-peer", "");
                    if (caller.Length > 0 && caller != pid && !_id.AllowIntro)
                        throw new SrvEx("This PC does not accept devices added by others", 403);
                    var paddrs = new List<string>();
                    if (pj["a"] is JsonArray pa) foreach (var x in pa) { var v = x?.GetValue<string>(); if (!string.IsNullOrEmpty(v)) paddrs.Add(v); }
                    var old = PeerStore.Load().FirstOrDefault(x => x.Id == pid);
                    if (old == null)
                        PeerStore.Upsert(new Peer { Id = pid, Name = (pj["n"]?.GetValue<string>() ?? "Device").Trim(), Token = ptok, Fp = pfp, Addrs = paddrs.Take(8).ToList() });
                    else if (string.Equals(old.Fp, pfp, StringComparison.OrdinalIgnoreCase))
                    {
                        old.Addrs = paddrs.Concat(old.Addrs).Distinct().Take(8).ToList();
                        PeerStore.Upsert(old);
                    }
                    PeersChanged?.Invoke();
                    await SendJson(o, 200, new JsonObject { ["ok"] = true, ["name"] = _id.Name });
                    break;
                }
                case "/api/dl-add":
                {
                    if (req.Method != "PUT") throw new SrvEx("Use PUT", 405);
                    if (!long.TryParse(req.H.GetValueOrDefault("content-length"), out var dlen)) throw new SrvEx("Length required", 411);
                    if (dlen > 256 * 1024) throw new SrvEx("Request too large", 400);
                    var bb = new byte[dlen];
                    var got = 0;
                    while (got < dlen)
                    {
                        var n = await inp.ReadAsync(bb, got, (int)(dlen - got));
                        if (n <= 0) throw new IOException("Request interrupted");
                        got += n;
                    }
                    Writable();
                    JsonObject body;
                    try { body = JsonNode.Parse(Encoding.UTF8.GetString(bb)) as JsonObject ?? throw new SrvEx("Bad request", 400); }
                    catch (JsonException) { throw new SrvEx("Bad request", 400); }
                    try
                    {
                        var dj = RemoteDl.Add(body, req.Q.GetValueOrDefault("from", ""));
                        await SendJson(o, 200, new JsonObject { ["ok"] = true, ["id"] = dj.Id });
                    }
                    catch (InvalidOperationException e) { throw new SrvEx(e.Message, 400); }
                    break;
                }
                case "/api/dl-list":
                    await SendJson(o, 200, new JsonObject { ["jobs"] = RemoteDl.ListJson() });
                    break;
                case "/api/dl-pause":
                    try { RemoteDl.Pause(Need(req, "id")); } catch (KeyNotFoundException e) { throw new SrvEx(e.Message, 404); }
                    await SendJson(o, 200, new JsonObject { ["ok"] = true });
                    break;
                case "/api/dl-resume":
                    Writable();
                    try { RemoteDl.Resume(Need(req, "id")); } catch (KeyNotFoundException e) { throw new SrvEx(e.Message, 404); }
                    await SendJson(o, 200, new JsonObject { ["ok"] = true });
                    break;
                case "/api/dl-cancel":
                    RemoteDl.Cancel(Need(req, "id"));
                    await SendJson(o, 200, new JsonObject { ["ok"] = true });
                    break;
                case "/api/dl-clear":
                    RemoteDl.ClearFinished();
                    await SendJson(o, 200, new JsonObject { ["ok"] = true });
                    break;
                case "/api/thumb":
                {
                    var t = Thumb(ToWin(Need(req, "path"))) ?? throw new SrvEx("No preview", 404);
                    await Send(o, 200, "image/jpeg", t);
                    break;
                }
                case "/api/put":
                {
                    if (req.Method != "PUT") throw new SrvEx("Use PUT", 405);
                    Writable();
                    if (!long.TryParse(req.H.GetValueOrDefault("content-length"), out var len)) throw new SrvEx("Length required", 411);
                    var path = ToWin(Need(req, "path"));
                    Directory.CreateDirectory(Path.GetDirectoryName(path)!);
                    var tmp = path + ".elxpart";
                    await using (var fs = new FileStream(tmp, FileMode.Create, FileAccess.Write, FileShare.None, 256 * 1024, true))
                    {
                        var buf = new byte[256 * 1024];
                        var left = len;
                        while (left > 0)
                        {
                            var n = await inp.ReadAsync(buf, 0, (int)Math.Min(buf.Length, left));
                            if (n <= 0) throw new IOException("Upload interrupted");
                            await fs.WriteAsync(buf.AsMemory(0, n));
                            left -= n;
                        }
                    }
                    File.Move(tmp, path, true);
                    if (long.TryParse(req.Q.GetValueOrDefault("mtime"), out var mt) && mt > 0)
                        File.SetLastWriteTimeUtc(path, DateTimeOffset.FromUnixTimeMilliseconds(mt).UtcDateTime);
                    await SendJson(o, 200, new JsonObject { ["ok"] = true });
                    break;
                }
                case "/api/mkdir":
                    Writable();
                    Directory.CreateDirectory(ToWin(Need(req, "path")));
                    await SendJson(o, 200, new JsonObject { ["ok"] = true });
                    break;
                case "/api/rename":
                {
                    Writable();
                    var a = ToWin(Need(req, "path"));
                    var b = ToWin(Need(req, "to"));
                    if (Directory.Exists(a)) Directory.Move(a, b); else File.Move(a, b);
                    await SendJson(o, 200, new JsonObject { ["ok"] = true });
                    break;
                }
                case "/api/delete":
                {
                    Writable();
                    var a = ToWin(Need(req, "path"));
                    if (Directory.Exists(a)) Directory.Delete(a, req.Q.GetValueOrDefault("recursive") == "1");
                    else File.Delete(a);
                    await SendJson(o, 200, new JsonObject { ["ok"] = true });
                    break;
                }
                case "/api/copy":
                {
                    Writable();
                    var a = ToWin(Need(req, "path"));
                    var b = ToWin(Need(req, "to"));
                    if (Directory.Exists(a)) CopyDir(a, b); else File.Copy(a, b, false);
                    await SendJson(o, 200, new JsonObject { ["ok"] = true });
                    break;
                }
                default:
                    throw new SrvEx("Unknown endpoint", 404);
            }
            return true;
        }
        catch (SrvEx e)
        {
            await SendJson(o, e.Status is >= 400 and <= 499 ? e.Status : 500, Err(e.Message));
            return false;
        }
        catch (UnauthorizedAccessException)
        {
            await SendJson(o, 403, Err("Windows denied access to this item"));
            return false;
        }
        catch (FileNotFoundException)
        {
            await SendJson(o, 404, Err("Not found"));
            return false;
        }
        catch (DirectoryNotFoundException)
        {
            await SendJson(o, 404, Err("Not found"));
            return false;
        }
        catch (Exception e)
        {
            await SendJson(o, 500, Err(e.Message));
            return false;
        }
    }

    /// <summary>Installed programs (from the Windows uninstall list) plus this program.</summary>
    private static JsonObject Apps()
    {
        var arr = new JsonArray();
        var seen = new HashSet<string>(StringComparer.OrdinalIgnoreCase) { "Shadow Explorer" };
        arr.Add(new JsonObject
        {
            ["n"] = "Shadow Explorer",
            ["p"] = "com.elena.explorer",
            ["v"] = "1.0." + Updater.CurrentBuild,
            ["c"] = Updater.CurrentBuild,
            ["s"] = false,
        });
        var places = new (RegistryKey Hive, string Path)[]
        {
            (Registry.LocalMachine, @"SOFTWARE\Microsoft\Windows\CurrentVersion\Uninstall"),
            (Registry.LocalMachine, @"SOFTWARE\WOW6432Node\Microsoft\Windows\CurrentVersion\Uninstall"),
            (Registry.CurrentUser, @"SOFTWARE\Microsoft\Windows\CurrentVersion\Uninstall"),
        };
        foreach (var (hive, path) in places)
        {
            try
            {
                using var k = hive.OpenSubKey(path);
                if (k == null) continue;
                foreach (var sn in k.GetSubKeyNames())
                {
                    try
                    {
                        using var s = k.OpenSubKey(sn);
                        if (s == null) continue;
                        var n = s.GetValue("DisplayName") as string;
                        if (string.IsNullOrWhiteSpace(n)) continue;
                        if (s.GetValue("SystemComponent") is int sc && sc == 1) continue;
                        if (!string.IsNullOrEmpty(s.GetValue("ParentKeyName") as string)) continue;
                        if (!seen.Add(n)) continue;
                        arr.Add(new JsonObject
                        {
                            ["n"] = n,
                            ["p"] = sn,
                            ["v"] = s.GetValue("DisplayVersion") as string ?? "",
                            ["c"] = 0,
                            ["s"] = false,
                        });
                    }
                    catch { }
                }
            }
            catch { }
        }
        return new JsonObject { ["platform"] = "windows", ["apps"] = arr, ["canInstall"] = true };
    }

    /// <summary>
    /// A paired phone sends an installer (.exe, .msi or .zip). It is saved in Downloads\ElenaApps and only runs
    /// after the person at this PC says yes. A new ShadowExplorer.exe replaces this program and restarts it.
    /// </summary>
    private async Task Install(Req req, Stream inp, SslStream o)
    {
        if (req.Method != "PUT") throw new SrvEx("Use PUT", 405);
        Writable();
        if (!long.TryParse(req.H.GetValueOrDefault("content-length"), out var len)) throw new SrvEx("Length required", 411);
        var name = Path.GetFileName(Need(req, "name"));
        var ext = Path.GetExtension(name).ToLowerInvariant();
        if (name.Length == 0 || ext is not (".exe" or ".msi" or ".zip"))
            throw new SrvEx("Only .exe, .msi and .zip files can be installed here", 400);
        var app = req.Q.GetValueOrDefault("app", "");
        var dir = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.UserProfile), "Downloads", "ElenaApps");
        Directory.CreateDirectory(dir);
        var path = Path.Combine(dir, name);
        var tmp = path + ".elxpart";
        await using (var fs = new FileStream(tmp, FileMode.Create, FileAccess.Write, FileShare.None, 256 * 1024, true))
        {
            var buf = new byte[256 * 1024];
            var left = len;
            while (left > 0)
            {
                var n = await inp.ReadAsync(buf, 0, (int)Math.Min(buf.Length, left));
                if (n <= 0) throw new IOException("Upload interrupted");
                await fs.WriteAsync(buf.AsMemory(0, n));
                left -= n;
            }
        }
        File.Move(tmp, path, true);

        var ask = ConfirmInstall ?? throw new SrvEx("This PC cannot ask for permission right now", 500);
        var question = ask(name, app);
        var done = await Task.WhenAny(question, Task.Delay(TimeSpan.FromSeconds(100)));
        if (done != question) throw new SrvEx("Nobody answered on the PC (the file is saved in Downloads\\ElenaApps)", 408);
        if (!await question) throw new SrvEx("Declined on the PC (the file is saved in Downloads\\ElenaApps)", 403);

        var self = app == "com.elena.explorer" && (name.Equals("ShadowExplorer.exe", StringComparison.OrdinalIgnoreCase) || name.Equals("ShadowExplorer32.exe", StringComparison.OrdinalIgnoreCase));
        if (self && !name.Equals(Updater.AssetName, StringComparison.OrdinalIgnoreCase))
            throw new SrvEx("This PC is " + (Environment.Is64BitProcess ? "64" : "32") + "-bit and needs " + Updater.AssetName + " (the file is saved in Downloads\\ElenaApps)", 400);
        if (self)
        {
            Updater.ApplyFile(path);
        }
        else if (ext == ".zip")
        {
            Process.Start(new ProcessStartInfo("explorer.exe", "/select,\"" + path + "\"") { UseShellExecute = true });
        }
        else
        {
            Process.Start(new ProcessStartInfo(path) { UseShellExecute = true, WorkingDirectory = dir });
        }
        await SendJson(o, 200, new JsonObject { ["ok"] = true, ["restart"] = self });
        if (self)
        {
            _ = Task.Run(async () =>
            {
                await Task.Delay(800);
                ExitRequested?.Invoke();
            });
        }
    }

    private static void CopyDir(string a, string b)
    {
        Directory.CreateDirectory(b);
        foreach (var f in Directory.GetFiles(a)) File.Copy(f, Path.Combine(b, Path.GetFileName(f)), false);
        foreach (var d in Directory.GetDirectories(a)) CopyDir(d, Path.Combine(b, Path.GetFileName(d)));
    }

    internal static string HideKey(string full) => full.TrimEnd('\\').ToLowerInvariant();

    private bool IsHiddenShare(string full)
    {
        var k = HideKey(full);
        lock (_id) return _id.HiddenShare.Contains(k);
    }

    private JsonObject Info()
    {
        var roots = new JsonArray();
        foreach (var d in DriveInfo.GetDrives())
        {
            try
            {
                if (!d.IsReady || d.DriveType is DriveType.CDRom or DriveType.NoRootDirectory) continue;
                var letter = d.Name.Substring(0, 2);
                if (IsHiddenShare(letter + "\\")) continue;
                var label = string.IsNullOrEmpty(d.VolumeLabel) ? letter : $"{d.VolumeLabel} ({letter})";
                roots.Add(new JsonObject { ["p"] = "/" + letter, ["l"] = label, ["t"] = d.TotalSize, ["f"] = d.AvailableFreeSpace });
            }
            catch { }
        }
        var power = SystemInformation.PowerStatus;
        var hasBattery = (power.BatteryChargeStatus & BatteryChargeStatus.NoSystemBattery) == 0 && power.BatteryLifePercent is >= 0f and <= 1f;
        var info = new JsonObject
        {
            ["id"] = _id.Id,
            ["name"] = _id.Name,
            ["ver"] = 3,
            ["dl"] = 1,
            ["yt"] = 1,
            ["platform"] = "windows",
            ["ro"] = _id.ReadOnly,
            ["roots"] = roots,
            ["addrs"] = new JsonArray(PcIdentity.LanAddresses().Select(a => (JsonNode?)JsonValue.Create($"{a}:{_id.Port}")).ToArray()),
        };
        if (hasBattery)
        {
            info["bat"] = (int)Math.Round(power.BatteryLifePercent * 100);
            info["chg"] = power.PowerLineStatus == PowerLineStatus.Online;
        }
        return info;
    }

    private static byte[]? Thumb(string path)
    {
        var ext = Path.GetExtension(path).ToLowerInvariant();
        if (ext is not (".jpg" or ".jpeg" or ".png" or ".gif" or ".bmp")) return null;
        try
        {
            using var img = Image.FromFile(path);
            var s = 256f / Math.Max(img.Width, img.Height);
            var w = Math.Max(1, (int)(img.Width * Math.Min(1f, s)));
            var h = Math.Max(1, (int)(img.Height * Math.Min(1f, s)));
            using var bmp = new Bitmap(w, h);
            using (var g = Graphics.FromImage(bmp))
            {
                g.InterpolationMode = System.Drawing.Drawing2D.InterpolationMode.HighQualityBicubic;
                g.DrawImage(img, 0, 0, w, h);
            }
            using var ms = new MemoryStream();
            bmp.Save(ms, ImageFormat.Jpeg);
            return ms.ToArray();
        }
        catch
        {
            return null;
        }
    }

    private static async Task SendFile(Req req, Stream o)
    {
        var file = new FileInfo(ToWin(Need(req, "path")));
        if (!file.Exists) throw new SrvEx("Not a file", 404);
        var total = file.Length;
        long start = 0, end = total - 1;
        var partial = false;
        if (req.H.TryGetValue("range", out var range) && total > 0)
        {
            var m = System.Text.RegularExpressions.Regex.Match(range.Trim(), "^bytes=(\\d*)-(\\d*)$");
            if (m.Success)
            {
                var a = m.Groups[1].Value;
                var b = m.Groups[2].Value;
                if (a.Length > 0)
                {
                    start = long.Parse(a);
                    if (b.Length > 0) end = Math.Min(long.Parse(b), total - 1);
                }
                else if (b.Length > 0) start = Math.Max(0, total - long.Parse(b));
                partial = true;
                if (start > end || start >= total) throw new SrvEx("Range not satisfiable", 416);
            }
        }
        var len = total == 0 ? 0 : end - start + 1;
        var head = new StringBuilder(partial ? "HTTP/1.1 206 Partial Content\r\n" : "HTTP/1.1 200 OK\r\n");
        head.Append("Content-Type: application/octet-stream\r\nAccept-Ranges: bytes\r\n");
        if (partial) head.Append($"Content-Range: bytes {start}-{end}/{total}\r\n");
        head.Append($"Content-Length: {len}\r\nConnection: keep-alive\r\n\r\n");
        await o.WriteAsync(Encoding.ASCII.GetBytes(head.ToString()));
        if (len > 0)
        {
            await using var fs = new FileStream(file.FullName, FileMode.Open, FileAccess.Read, FileShare.ReadWrite | FileShare.Delete, 256 * 1024, true);
            fs.Seek(start, SeekOrigin.Begin);
            var buf = new byte[256 * 1024];
            var left = len;
            while (left > 0)
            {
                var n = await fs.ReadAsync(buf.AsMemory(0, (int)Math.Min(buf.Length, left)));
                if (n <= 0) throw new IOException("file shrank while sending");
                await o.WriteAsync(buf.AsMemory(0, n));
                left -= n;
            }
        }
    }
}
