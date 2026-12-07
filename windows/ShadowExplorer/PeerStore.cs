using System.Text;
using System.Text.Json;

namespace ShadowExplorer;

/// <summary>A paired phone. Same data as the pairing code of the Android app.</summary>
public sealed class Peer
{
    public string Id { get; set; } = "";
    public string Name { get; set; } = "Device";
    public string Token { get; set; } = "";
    public string Fp { get; set; } = "";
    public List<string> Addrs { get; set; } = new();
}

public static class PeerStore
{
    private static readonly string Dir = Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), "ShadowExplorer");
    private static readonly string FilePath = Path.Combine(Dir, "peers.json");
    private static readonly object Lock = new();

    public static List<Peer> Load()
    {
        lock (Lock)
        {
            try
            {
                if (!File.Exists(FilePath)) return new List<Peer>();
                return JsonSerializer.Deserialize<List<Peer>>(File.ReadAllText(FilePath)) ?? new List<Peer>();
            }
            catch
            {
                return new List<Peer>();
            }
        }
    }

    public static void Save(List<Peer> peers)
    {
        lock (Lock)
        {
            Directory.CreateDirectory(Dir);
            File.WriteAllText(FilePath, JsonSerializer.Serialize(peers, new JsonSerializerOptions { WriteIndented = true }));
        }
    }

    public static void Upsert(Peer p)
    {
        var l = Load();
        var i = l.FindIndex(x => x.Id == p.Id);
        if (i >= 0) l[i] = p; else l.Add(p);
        Save(l);
    }

    public static void Remove(string id)
    {
        var l = Load();
        l.RemoveAll(x => x.Id == id);
        Save(l);
    }

    /// <summary>Reads a pairing code made by the phone (My pairing code &gt; Copy code).</summary>
    public static Peer? ParseCode(string raw)
    {
        try
        {
            var s = new string(raw.Where(c => !char.IsWhiteSpace(c)).ToArray());
            if (s.StartsWith("ELX1-")) s = s.Substring(5);
            s = s.Replace('-', '+').Replace('_', '/');
            while (s.Length % 4 != 0) s += "=";
            var json = Encoding.UTF8.GetString(Convert.FromBase64String(s));
            using var d = JsonDocument.Parse(json);
            var r = d.RootElement;
            var p = new Peer
            {
                Id = r.GetProperty("id").GetString() ?? "",
                Name = r.TryGetProperty("n", out var n) ? (n.GetString() ?? "Device") : "Device",
                Token = r.GetProperty("t").GetString() ?? "",
                Fp = r.GetProperty("f").GetString() ?? "",
            };
            if (r.TryGetProperty("a", out var a) && a.ValueKind == JsonValueKind.Array)
                foreach (var x in a.EnumerateArray()) if (x.GetString() is { } t) p.Addrs.Add(t);
            if (p.Id.Length == 0 || p.Token.Length == 0 || p.Fp.Length == 0) return null;
            return p;
        }
        catch
        {
            return null;
        }
    }
}
