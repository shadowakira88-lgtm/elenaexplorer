using System.Net.Http.Headers;
using System.Text;
using System.Text.Json;

namespace ShadowExplorer;

/// <summary>Internet address directory on Supabase (IP and port only, never the token).</summary>
public static class Wan
{
    private const string Url = "https://iymtwfportqhexgymvsl.supabase.co";
    private const string Key = "sb_publishable_blDMxiY0SMSCApi7_1Hbyw_2ug13F90";
    private static readonly HttpClient Http = new() { Timeout = TimeSpan.FromSeconds(10) };
    private static readonly Dictionary<string, (string? hp, DateTime at)> Cache = new();

    public static string Status { get; private set; } = "Off";

    private static async Task<string> Rpc(string fn, object body, CancellationToken ct)
    {
        using var req = new HttpRequestMessage(HttpMethod.Post, $"{Url}/rest/v1/rpc/{fn}");
        req.Headers.Add("apikey", Key);
        req.Headers.Authorization = new AuthenticationHeaderValue("Bearer", Key);
        req.Content = new StringContent(JsonSerializer.Serialize(body), Encoding.UTF8, "application/json");
        using var r = await Http.SendAsync(req, ct);
        if (!r.IsSuccessStatusCode) throw new Exception("HTTP " + (int)r.StatusCode);
        return await r.Content.ReadAsStringAsync(ct);
    }

    public static async Task Publish(PcIdentity pc)
    {
        try
        {
            var port = pc.WanPort > 0 ? pc.WanPort : pc.Port;
            var s = await Rpc("shadow_device_ping", new { p_id = pc.Id, p_name = pc.Name, p_port = port, p_secret = pc.WanSecret }, CancellationToken.None);
            using var d = JsonDocument.Parse(s);
            Status = $"Published {d.RootElement.GetProperty("ip").GetString()}:{d.RootElement.GetProperty("port").GetInt32()}";
        }
        catch (Exception e)
        {
            Status = "Could not publish (" + e.Message + ")";
        }
    }

    public static async Task<string?> Lookup(string id, CancellationToken ct)
    {
        lock (Cache)
            if (Cache.TryGetValue(id, out var c) && DateTime.UtcNow - c.at < TimeSpan.FromSeconds(60)) return c.hp;
        try
        {
            var s = (await Rpc("shadow_device_lookup", new { p_id = id }, ct)).Trim();
            string? hp = null;
            if (s.Length > 0 && s != "null")
            {
                using var d = JsonDocument.Parse(s);
                var ip = d.RootElement.GetProperty("ip").GetString();
                var port = d.RootElement.GetProperty("port").GetInt32();
                if (!string.IsNullOrEmpty(ip) && port > 0) hp = $"{ip}:{port}";
            }
            lock (Cache) Cache[id] = (hp, DateTime.UtcNow);
            return hp;
        }
        catch
        {
            return null;
        }
    }
}
