using System.Net;
using System.Net.Sockets;
using System.Net.Http.Headers;
using System.Net.Security;
using System.Security.Cryptography;
using System.Text.Json;

namespace ShadowExplorer;

public sealed class PhoneException : Exception
{
    public int Status { get; }
    public PhoneException(string msg, int status) : base(msg) { Status = status; }
}

public sealed record RootInfo(string Path, string Label, long Total = 0, long Free = 0);
public sealed record PhoneInfo(string Id, string Name, bool ReadOnly, List<RootInfo> Roots, List<string> Addrs);
public sealed record Entry(string Name, bool IsDir, long Size, long MTime);

/// <summary>Talks to one phone's Shadow Explorer server (HTTPS, pinned certificate, X-Token header).</summary>
public sealed class PhoneClient
{
    public Peer Peer { get; }
    private readonly HttpClient _http;
    private string? _base;
    private PhoneInfo? _info;
    private DateTime _infoAt = DateTime.MinValue;

    public string? BaseAddress => _base;

    public PhoneClient(Peer p)
    {
        Peer = p;
        _http = Make(p.Fp);
    }

    private static HttpClient Make(string fp)
    {
        var h = new SocketsHttpHandler
        {
            ConnectTimeout = TimeSpan.FromSeconds(5),
            PooledConnectionIdleTimeout = TimeSpan.FromSeconds(15),
            SslOptions = new SslClientAuthenticationOptions
            {
                RemoteCertificateValidationCallback = (sender, cert, chain, errors) =>
                    cert != null &&
                    string.Equals(Convert.ToHexString(SHA256.HashData(cert.GetRawCertData())), fp, StringComparison.OrdinalIgnoreCase),
            },
        };
        return new HttpClient(h) { Timeout = Timeout.InfiniteTimeSpan, DefaultRequestVersion = HttpVersion.Version11 };
    }

    private static string Q(params (string k, string v)[] q) =>
        q.Length == 0 ? "" : "?" + string.Join("&", q.Select(x => x.k + "=" + Uri.EscapeDataString(x.v)));

    private async Task<string> Base(CancellationToken ct)
    {
        if (_base != null) return _base;
        PhoneException? last = null;
        foreach (var a in Peer.Addrs)
        {
            try
            {
                using var cts = CancellationTokenSource.CreateLinkedTokenSource(ct);
                cts.CancelAfter(TimeSpan.FromSeconds(8));
                using var req = new HttpRequestMessage(HttpMethod.Get, $"https://{a}/api/info");
                req.Headers.Add("X-Token", Peer.Token);
                using var r = await _http.SendAsync(req, cts.Token);
                if (r.IsSuccessStatusCode)
                {
                    _base = a;
                    return a;
                }
                if ((int)r.StatusCode == 401) throw new PhoneException("Access denied - pair this phone again", 401);
            }
            catch (PhoneException e)
            {
                last = e;
            }
            catch (Exception e) when (e is not OperationCanceledException || !ct.IsCancellationRequested)
            {
                last = new PhoneException(await Diagnose(a, e), 0);
            }
        }
        // Last resort: the internet address the device published in the Supabase directory.
        var wan = await Wan.Lookup(Peer.Id, ct);
        if (wan != null && !Peer.Addrs.Contains(wan))
        {
            try
            {
                using var cts = CancellationTokenSource.CreateLinkedTokenSource(ct);
                cts.CancelAfter(TimeSpan.FromSeconds(8));
                using var req = new HttpRequestMessage(HttpMethod.Get, $"https://{wan}/api/info");
                req.Headers.Add("X-Token", Peer.Token);
                using var r = await _http.SendAsync(req, cts.Token);
                if (r.IsSuccessStatusCode)
                {
                    _base = wan;
                    return wan;
                }
            }
            catch (Exception e) when (e is not OperationCanceledException || !ct.IsCancellationRequested)
            {
            }
        }
        throw last ?? new PhoneException(Peer.Name + " has no known address", 0);
    }

    /// <summary>Finds out where a failed connection stops: opening the connection, or the secure (TLS) handshake.</summary>
    private static async Task<string> Diagnose(string addr, Exception first)
    {
        var phase = "opening the connection";
        try
        {
            var i = addr.LastIndexOf(':');
            var host = addr.Substring(0, i);
            var port = int.Parse(addr.Substring(i + 1));
            using var tcp = new TcpClient();
            using var c1 = new CancellationTokenSource(TimeSpan.FromSeconds(5));
            await tcp.ConnectAsync(host, port, c1.Token);
            phase = "the secure handshake";
            using var ssl = new SslStream(tcp.GetStream(), false, (_, _, _, _) => true);
            using var c2 = new CancellationTokenSource(TimeSpan.FromSeconds(8));
            await ssl.AuthenticateAsClientAsync(new SslClientAuthenticationOptions { TargetHost = host }, c2.Token);
            return $"{addr}: connection and TLS work ({ssl.SslProtocol}), but the phone did not answer the request ({first.GetType().Name}: {first.Message})";
        }
        catch (OperationCanceledException)
        {
            return $"Cannot reach {addr}: timed out while {phase}" +
                   (phase == "opening the connection" ? " (PC and phone are probably not on the same network, or the phone's IP changed)" : "");
        }
        catch (Exception e)
        {
            var inner = e.InnerException != null ? " / " + e.InnerException.Message : "";
            return $"Cannot reach {addr}: failed while {phase}: {e.GetType().Name}: {e.Message}{inner}";
        }
    }

    private static async Task<string> ErrText(HttpResponseMessage r)
    {
        try
        {
            var t = await r.Content.ReadAsStringAsync();
            using var d = JsonDocument.Parse(t);
            if (d.RootElement.TryGetProperty("error", out var e)) return e.GetString() ?? ("HTTP " + (int)r.StatusCode);
        }
        catch
        {
        }
        return "HTTP " + (int)r.StatusCode;
    }

    private async Task<HttpResponseMessage> Send(HttpMethod m, string ep, (string, string)[] q, HttpContent? body,
        HttpCompletionOption opt, string? range, CancellationToken ct)
    {
        var b = await Base(ct);
        using var req = new HttpRequestMessage(m, $"https://{b}/api/{ep}{Q(q)}");
        req.Headers.Add("X-Token", Peer.Token);
        if (range != null) req.Headers.TryAddWithoutValidation("Range", range);
        req.Content = body;
        HttpResponseMessage r;
        try
        {
            r = await _http.SendAsync(req, opt, ct);
        }
        catch (HttpRequestException e)
        {
            _base = null;
            throw new PhoneException("Connection failed: " + e.Message, 0);
        }
        if (!r.IsSuccessStatusCode)
        {
            var t = await ErrText(r);
            var code = (int)r.StatusCode;
            r.Dispose();
            throw new PhoneException(t, code);
        }
        return r;
    }

    public async Task<PhoneInfo> Info(bool fresh = false, CancellationToken ct = default)
    {
        if (!fresh && _info != null && (DateTime.UtcNow - _infoAt).TotalSeconds < 15) return _info;
        using var r = await Send(HttpMethod.Get, "info", Array.Empty<(string, string)>(), null, HttpCompletionOption.ResponseContentRead, null, ct);
        using var d = JsonDocument.Parse(await r.Content.ReadAsStringAsync(ct));
        var e = d.RootElement;
        var roots = new List<RootInfo>();
        if (e.TryGetProperty("roots", out var ra))
            foreach (var x in ra.EnumerateArray())
                roots.Add(new RootInfo(x.GetProperty("p").GetString() ?? "", x.GetProperty("l").GetString() ?? "Storage",
                    x.TryGetProperty("t", out var tt) && tt.TryGetInt64(out var tv) ? tv : 0,
                    x.TryGetProperty("f", out var ff) && ff.TryGetInt64(out var fv) ? fv : 0));
        var addrs = new List<string>();
        if (e.TryGetProperty("addrs", out var aa))
            foreach (var x in aa.EnumerateArray()) if (x.GetString() is { } s) addrs.Add(s);
        _info = new PhoneInfo(
            e.TryGetProperty("id", out var id) ? id.GetString() ?? "" : "",
            e.TryGetProperty("name", out var nm) ? nm.GetString() ?? Peer.Name : Peer.Name,
            e.TryGetProperty("ro", out var ro) && ro.ValueKind == JsonValueKind.True,
            roots, addrs);
        _infoAt = DateTime.UtcNow;
        return _info;
    }

    public async Task<List<Entry>> List(string path, CancellationToken ct = default)
    {
        using var r = await Send(HttpMethod.Get, "list", new[] { ("path", path) }, null, HttpCompletionOption.ResponseContentRead, null, ct);
        using var d = JsonDocument.Parse(await r.Content.ReadAsStringAsync(ct));
        var l = new List<Entry>();
        foreach (var x in d.RootElement.GetProperty("entries").EnumerateArray())
            l.Add(new Entry(x.GetProperty("n").GetString() ?? "", x.GetProperty("d").GetBoolean(),
                x.TryGetProperty("s", out var s) ? s.GetInt64() : 0, x.TryGetProperty("m", out var m) ? m.GetInt64() : 0));
        return l;
    }

    public async Task<Entry?> Stat(string path, CancellationToken ct = default)
    {
        try
        {
            using var r = await Send(HttpMethod.Get, "stat", new[] { ("path", path) }, null, HttpCompletionOption.ResponseContentRead, null, ct);
            using var d = JsonDocument.Parse(await r.Content.ReadAsStringAsync(ct));
            var x = d.RootElement;
            return new Entry(x.GetProperty("n").GetString() ?? "", x.GetProperty("d").GetBoolean(),
                x.TryGetProperty("s", out var s) ? s.GetInt64() : 0, x.TryGetProperty("m", out var m) ? m.GetInt64() : 0);
        }
        catch (PhoneException e) when (e.Status == 404)
        {
            return null;
        }
    }

    /// <summary>Opens a file for reading. The caller disposes the response.</summary>
    /// <summary>Tells this device about <paramref name="who"/>. Returns null when accepted, else why not.</summary>
    public async Task<string?> Introduce(Peer who, string myId, CancellationToken ct)
    {
        try
        {
            var b = await Base(ct);
            var body = new System.Text.Json.Nodes.JsonObject
            {
                ["id"] = who.Id, ["n"] = who.Name, ["t"] = who.Token, ["f"] = who.Fp,
                ["a"] = new System.Text.Json.Nodes.JsonArray(who.Addrs.Select(a => (System.Text.Json.Nodes.JsonNode?)System.Text.Json.Nodes.JsonValue.Create(a)).ToArray()),
            };
            using var req = new HttpRequestMessage(HttpMethod.Post, $"https://{b}/api/pair");
            req.Headers.Add("X-Token", Peer.Token);
            req.Headers.Add("X-Peer", myId);
            req.Content = new StringContent(body.ToJsonString(), System.Text.Encoding.UTF8, "application/json");
            using var cts = CancellationTokenSource.CreateLinkedTokenSource(ct);
            cts.CancelAfter(TimeSpan.FromSeconds(15));
            using var r = await _http.SendAsync(req, cts.Token);
            if (r.IsSuccessStatusCode) return null;
            return (int)r.StatusCode switch
            {
                403 => Peer.Name + " does not allow other devices to add devices (turn it on there)",
                404 => Peer.Name + " runs an older version that cannot do this",
                _ => Peer.Name + " said no (" + (int)r.StatusCode + ")",
            };
        }
        catch (Exception e)
        {
            return Peer.Name + ": " + e.Message;
        }
    }

    public Task<HttpResponseMessage> Get(string path, string? range, CancellationToken ct) =>
        Send(HttpMethod.Get, "get", new[] { ("path", path) }, null, HttpCompletionOption.ResponseHeadersRead, range, ct);

    public async Task Put(string path, Stream data, long length, long mtime, CancellationToken ct)
    {
        var c = new StreamContent(data);
        c.Headers.ContentType = new MediaTypeHeaderValue("application/octet-stream");
        c.Headers.ContentLength = length;
        using var r = await Send(HttpMethod.Put, "put", new[] { ("path", path), ("mtime", mtime.ToString()) }, c,
            HttpCompletionOption.ResponseContentRead, null, ct);
    }

    private async Task Post(string ep, (string, string)[] q, CancellationToken ct)
    {
        using var r = await Send(HttpMethod.Post, ep, q, new ByteArrayContent(Array.Empty<byte>()), HttpCompletionOption.ResponseContentRead, null, ct);
    }

    // ---- remote control of this device ----

    public async Task<JsonElement> RcInfo(CancellationToken ct = default)
    {
        using var r = await Send(HttpMethod.Get, "rc-info", Array.Empty<(string, string)>(), null, HttpCompletionOption.ResponseContentRead, null, ct);
        using var d = JsonDocument.Parse(await r.Content.ReadAsStringAsync(ct));
        return d.RootElement.Clone();
    }

    public Task RcPost(string ep, CancellationToken ct, params (string, string)[] q) => Post(ep, q, ct);

    /// <summary>The newest picture of the other screen; jpg is null when nothing changed since [since].</summary>
    public async Task<(long seq, byte[]? jpg)> RcFrame(int w, int q, long since, CancellationToken ct, bool cursor = true)
    {
        using var r = await Send(HttpMethod.Get, "rc-frame", new[] { ("w", w.ToString()), ("q", q.ToString()), ("since", since.ToString()), ("cur", cursor ? "1" : "0") }, null,
            HttpCompletionOption.ResponseContentRead, null, ct);
        long seq = r.Headers.TryGetValues("X-Seq", out var v) && long.TryParse(v.FirstOrDefault(), out var sv) ? sv : 0;
        if ((int)r.StatusCode == 204) return (seq, null);
        return (seq, await r.Content.ReadAsByteArrayAsync(ct));
    }

    public Task Mkdir(string path, CancellationToken ct = default) => Post("mkdir", new[] { ("path", path) }, ct);
    public Task Delete(string path, CancellationToken ct = default) => Post("delete", new[] { ("path", path), ("recursive", "1") }, ct);
    public Task Rename(string from, string to, CancellationToken ct = default) => Post("rename", new[] { ("path", from), ("to", to) }, ct);
    public Task Copy(string from, string to, CancellationToken ct = default) => Post("copy", new[] { ("path", from), ("to", to) }, ct);
}
