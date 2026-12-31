using System.Drawing;
using System.Drawing.Drawing2D;
using System.Drawing.Imaging;
using System.Runtime.InteropServices;
using System.Security.Cryptography;
using System.Text;
using System.Windows.Forms;

namespace ShadowExplorer;

/// <summary>Remote control of this PC: the screen as JPEG pictures, and mouse / keyboard input from a paired phone.</summary>
internal static class PcRc
{
    [DllImport("user32.dll")] private static extern bool SetCursorPos(int x, int y);
    [DllImport("user32.dll")] private static extern void mouse_event(uint flags, uint dx, uint dy, int data, UIntPtr extra);
    [DllImport("user32.dll")] private static extern void keybd_event(byte vk, byte scan, uint flags, UIntPtr extra);
    [DllImport("user32.dll", SetLastError = true)] private static extern uint SendInput(uint n, INPUT[] inputs, int size);

    private const uint LEFTDOWN = 0x2, LEFTUP = 0x4, RIGHTDOWN = 0x8, RIGHTUP = 0x10, WHEEL = 0x800;
    private const uint KEYUP = 0x2;

    [StructLayout(LayoutKind.Sequential)]
    private struct MOUSEINPUT { public int dx; public int dy; public uint mouseData; public uint dwFlags; public uint time; public IntPtr dwExtraInfo; }

    [StructLayout(LayoutKind.Sequential)]
    private struct KEYBDINPUT { public ushort wVk; public ushort wScan; public uint dwFlags; public uint time; public IntPtr dwExtraInfo; }

    [StructLayout(LayoutKind.Explicit)]
    private struct InputUnion
    {
        [FieldOffset(0)] public MOUSEINPUT mi;
        [FieldOffset(0)] public KEYBDINPUT ki;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct INPUT { public uint type; public InputUnion u; }

    private static long _seq;
    private static byte[]? _lastHash;
    private static byte[]? _lastJpeg;
    private static int _lastW, _lastQ;
    private static bool _lastC = true;
    private static readonly object Lock = new();

    /// <summary>Which display is shown and controlled (0 = first). A PC can have several.</summary>
    public static int Current;

    /// <summary>A controlling device in touch mode switches the pointer picture off.</summary>
    public static bool CursorOn = true;

    public static int DisplayCount => Math.Max(1, Screen.AllScreens.Length);

    private static Rectangle Bounds()
    {
        var all = Screen.AllScreens;
        if (all.Length == 0) return new Rectangle(0, 0, 1920, 1080);
        return all[Math.Clamp(Current, 0, all.Length - 1)].Bounds;
    }

    public static string DisplayName(int i)
    {
        var all = Screen.AllScreens;
        if (i < 0 || i >= all.Length) return "Display " + (i + 1);
        var b = all[i].Bounds;
        return $"Display {i + 1}{(all[i].Primary ? " (main)" : "")} {b.Width}x{b.Height}";
    }

    public static (int w, int h) ScreenSize()
    {
        var b = Bounds();
        return (b.Width, b.Height);
    }

    /// <summary>Newest picture of the screen. [since] equal to the returned sequence number means "nothing changed" (jpeg = null).</summary>
    public static (long seq, byte[]? jpeg) Frame(int w, int q, long since, bool cursor = true)
    {
        cursor = cursor && CursorOn;
        lock (Lock)
        {
            var b = Bounds();
            using var full = new Bitmap(b.Width, b.Height, PixelFormat.Format32bppRgb);
            using (var g = Graphics.FromImage(full))
            {
                g.CopyFromScreen(b.X, b.Y, 0, 0, b.Size);
                // the mouse pointer is not part of a screen copy: draw a small arrow where it is
                if (cursor)
                {
                    var p = Cursor.Position;
                    var cx = p.X - b.X;
                    var cy = p.Y - b.Y;
                    g.SmoothingMode = SmoothingMode.AntiAlias;
                    var arrow = new[] { new Point(cx, cy), new Point(cx, cy + 20), new Point(cx + 5, cy + 15), new Point(cx + 9, cy + 23), new Point(cx + 12, cy + 21), new Point(cx + 8, cy + 14), new Point(cx + 15, cy + 14) };
                    g.FillPolygon(Brushes.White, arrow);
                    g.DrawPolygon(Pens.Black, arrow);
                }
            }
            var tw = Math.Min(w, b.Width);
            var th = Math.Max(1, b.Height * tw / b.Width);
            using var small = new Bitmap(tw, th, PixelFormat.Format32bppRgb);
            using (var g2 = Graphics.FromImage(small))
            {
                g2.InterpolationMode = InterpolationMode.HighQualityBicubic;
                g2.DrawImage(full, 0, 0, tw, th);
            }
            using var ms = new MemoryStream();
            var enc = ImageCodecInfo.GetImageEncoders().First(e => e.FormatID == ImageFormat.Jpeg.Guid);
            using var ep = new EncoderParameters(1);
            ep.Param[0] = new EncoderParameter(System.Drawing.Imaging.Encoder.Quality, (long)Math.Clamp(q, 20, 90));
            small.Save(ms, enc, ep);
            var jpg = ms.ToArray();
            var h = SHA1.HashData(jpg);
            if (_lastHash == null || !h.AsSpan().SequenceEqual(_lastHash) || _lastW != w || _lastQ != q || _lastC != cursor)
            {
                _lastHash = h;
                _lastW = w;
                _lastQ = q;
                _lastC = cursor;
                _lastJpeg = jpg;
                _seq++;
            }
            return (_seq, since == _seq ? null : _lastJpeg);
        }
    }

    private static Point ToScreen(double nx, double ny)
    {
        var b = Bounds();
        return new Point(b.X + (int)(Math.Clamp(nx, 0, 1) * (b.Width - 1)), b.Y + (int)(Math.Clamp(ny, 0, 1) * (b.Height - 1)));
    }

    /// <summary>A tap is a left click, a long press is a right click.</summary>
    public static void Tap(double nx, double ny, long ms)
    {
        var p = ToScreen(nx, ny);
        SetCursorPos(p.X, p.Y);
        Thread.Sleep(20);
        if (ms >= 450)
        {
            mouse_event(RIGHTDOWN, 0, 0, 0, UIntPtr.Zero);
            mouse_event(RIGHTUP, 0, 0, 0, UIntPtr.Zero);
        }
        else
        {
            mouse_event(LEFTDOWN, 0, 0, 0, UIntPtr.Zero);
            mouse_event(LEFTUP, 0, 0, 0, UIntPtr.Zero);
        }
    }

    /// <summary>A quick swipe scrolls the page under the pointer; a slow one (about a second) drags with the left button.</summary>
    public static void Swipe(double x1, double y1, double x2, double y2, long ms)
    {
        var a = ToScreen(x1, y1);
        var b = ToScreen(x2, y2);
        SetCursorPos(a.X, a.Y);
        Thread.Sleep(20);
        if (ms >= 700)
        {
            mouse_event(LEFTDOWN, 0, 0, 0, UIntPtr.Zero);
            const int steps = 12;
            for (var i = 1; i <= steps; i++)
            {
                SetCursorPos(a.X + (b.X - a.X) * i / steps, a.Y + (b.Y - a.Y) * i / steps);
                Thread.Sleep(15);
            }
            mouse_event(LEFTUP, 0, 0, 0, UIntPtr.Zero);
        }
        else
        {
            var delta = (int)((y2 - y1) * 3600); // finger up = page goes down (negative wheel)
            if (delta != 0) mouse_event(WHEEL, 0, 0, delta, UIntPtr.Zero);
        }
    }

    private static void Key(byte vk, params byte[] mods)
    {
        foreach (var m in mods) keybd_event(m, 0, 0, UIntPtr.Zero);
        keybd_event(vk, 0, 0, UIntPtr.Zero);
        keybd_event(vk, 0, KEYUP, UIntPtr.Zero);
        foreach (var m in mods.Reverse()) keybd_event(m, 0, KEYUP, UIntPtr.Zero);
    }

    /// <summary>Moves the pointer by a fraction of the screen (a phone used as a touchpad).</summary>
    public static void Move(double dx, double dy)
    {
        var b = Bounds();
        var p = Cursor.Position;
        SetCursorPos(Math.Clamp(p.X + (int)(dx * b.Width), b.Left, b.Right - 1), Math.Clamp(p.Y + (int)(dy * b.Height), b.Top, b.Bottom - 1));
    }

    /// <summary>Mouse wheel: dy &lt; 0 = up, dx &gt; 0 = right (notches).</summary>
    public static void Scroll(int dx, int dy)
    {
        if (dy != 0) mouse_event(WHEEL, 0, 0, -dy * 360, UIntPtr.Zero);
        if (dx != 0) mouse_event(0x1000, 0, 0, dx * 360, UIntPtr.Zero);
    }

    [DllImport("user32.dll")] private static extern uint MapVirtualKey(uint code, uint type);

    /// <summary>PC to PC: puts the pointer at a spot and presses or releases a button there (a = move, down, up; b = l, r, m).</summary>
    public static void MouseAt(double nx, double ny, string a, string b)
    {
        var p = ToScreen(nx, ny);
        SetCursorPos(p.X, p.Y);
        uint f = 0;
        if (a == "down") f = b == "r" ? RIGHTDOWN : b == "m" ? 0x20u : LEFTDOWN;
        else if (a == "up") f = b == "r" ? RIGHTUP : b == "m" ? 0x40u : LEFTUP;
        else if (a != "move") throw new InvalidOperationException("Unknown action");
        if (f != 0) mouse_event(f, 0, 0, 0, UIntPtr.Zero);
    }

    /// <summary>PC to PC: one real key press or release, the way a keyboard on this PC would make it.</summary>
    public static void VKey(uint vk, uint sc, bool ext, bool up)
    {
        if (vk == 0 || vk > 254) throw new InvalidOperationException("Unknown key");
        if (sc == 0) sc = MapVirtualKey(vk, 0);
        keybd_event((byte)vk, (byte)sc, (up ? KEYUP : 0u) | (ext ? 1u : 0u), UIntPtr.Zero);
    }

    /// <summary>Smooth scrolling in wheel units (120 = one notch): v &gt; 0 = up, h &gt; 0 = right.</summary>
    public static void Wheel(int v, int h)
    {
        if (v != 0) mouse_event(WHEEL, 0, 0, Math.Clamp(v, -1200, 1200), UIntPtr.Zero);
        if (h != 0) mouse_event(0x1000, 0, 0, Math.Clamp(h, -1200, 1200), UIntPtr.Zero);
    }

    public static void Click(string btn)
    {
        if (btn == "r") { mouse_event(RIGHTDOWN, 0, 0, 0, UIntPtr.Zero); mouse_event(RIGHTUP, 0, 0, 0, UIntPtr.Zero); }
        else if (btn == "l") { mouse_event(LEFTDOWN, 0, 0, 0, UIntPtr.Zero); mouse_event(LEFTUP, 0, 0, 0, UIntPtr.Zero); }
        else throw new InvalidOperationException("Unknown button");
    }

    public static void Dpad(string k)
    {
        switch (k)
        {
            case "up": Key(0x26); break;
            case "down": Key(0x28); break;
            case "left": Key(0x25); break;
            case "right": Key(0x27); break;
            case "ok": Key(0x0D); break;
            default: throw new InvalidOperationException("Unknown key");
        }
    }

    public static void KeyName(string k)
    {
        const byte VK_BACK = 0x08, VK_RETURN = 0x0D, VK_MENU = 0x12, VK_LEFT = 0x25, VK_TAB = 0x09, VK_LWIN = 0x5B;
        switch (k)
        {
            case "back": Key(VK_LEFT, VK_MENU); break; // Alt+Left: back in a browser or Explorer
            case "home": Key(VK_LWIN); break; // Start menu
            case "recents": Key(VK_TAB, VK_LWIN); break; // Win+Tab: all windows
            case "forward": Key(0x27, VK_MENU); break; // Alt+Right
            case "backspace": Key(VK_BACK); break;
            case "enter": Key(VK_RETURN); break;
            default: throw new InvalidOperationException("Unknown key");
        }
    }

    /// <summary>Types the text into whatever has the keyboard focus (as real unicode keystrokes).</summary>
    public static void Text(string t)
    {
        foreach (var ch in t)
        {
            var down = new INPUT { type = 1 };
            down.u.ki = new KEYBDINPUT { wVk = 0, wScan = ch, dwFlags = 0x4 };
            var up = new INPUT { type = 1 };
            up.u.ki = new KEYBDINPUT { wVk = 0, wScan = ch, dwFlags = 0x4 | KEYUP };
            SendInput(2, new[] { down, up }, Marshal.SizeOf<INPUT>());
        }
    }
}
