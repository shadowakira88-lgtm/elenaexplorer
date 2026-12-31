using System.Drawing;
using System.Drawing.Drawing2D;
using System.Globalization;
using System.Runtime.InteropServices;
using System.Text.Json;

namespace ShadowExplorer;

/// <summary>Sees and controls the screen of a paired device (phone, box, Pi or another PC) from this PC.</summary>
public sealed class RemoteForm : Form
{
    private sealed class ScreenView : Control
    {
        public Bitmap? Image;
        public bool Fill;
        public float Zoom = 1f;
        public PointF Pan;
        public Point? Touch;
        public int TouchKind; // 0 touching, 1 held (a long press), 2 dragging

        public ScreenView()
        {
            SetStyle(ControlStyles.AllPaintingInWmPaint | ControlStyles.UserPaint | ControlStyles.OptimizedDoubleBuffer | ControlStyles.Selectable, true);
            TabStop = true;
            BackColor = Color.Black;
        }

        public RectangleF Target()
        {
            if (Image == null || Width < 2 || Height < 2) return new RectangleF(0, 0, Math.Max(1, Width), Math.Max(1, Height));
            RectangleF b;
            if (Fill) b = new RectangleF(0, 0, Width, Height);
            else
            {
                var r = Image.Width / (float)Image.Height;
                float w = Width;
                float h = Width / r;
                if (h > Height) { h = Height; w = Height * r; }
                b = new RectangleF((Width - w) / 2, (Height - h) / 2, w, h);
            }
            if (Zoom <= 1.001f) return b;
            // zoomed: the same picture, bigger, around the middle of the view and moved by Pan
            var cx = Width / 2f;
            var cy = Height / 2f;
            return new RectangleF(cx + (b.X - cx) * Zoom + Pan.X, cy + (b.Y - cy) * Zoom + Pan.Y, b.Width * Zoom, b.Height * Zoom);
        }

        /// <summary>Zooms by a factor around a point of the view (the point stays where it is). The picture never leaves the view.</summary>
        public void ZoomBy(float f, PointF focus)
        {
            var z0 = Zoom;
            var z1 = Math.Clamp(z0 * f, 1f, 6f);
            var cx = Width / 2f;
            var cy = Height / 2f;
            var nx = focus.X - cx - (focus.X - cx - Pan.X) * (z1 / z0);
            var ny = focus.Y - cy - (focus.Y - cy - Pan.Y) * (z1 / z0);
            Zoom = z1;
            SetPan(z1 <= 1.001f ? new PointF(0, 0) : new PointF(nx, ny));
        }

        public void MovePan(float dx, float dy) => SetPan(new PointF(Pan.X + dx, Pan.Y + dy));

        private void SetPan(PointF p)
        {
            var mx = (Zoom - 1f) * Width / 2f;
            var my = (Zoom - 1f) * Height / 2f;
            Pan = new PointF(Math.Clamp(p.X, -mx, mx), Math.Clamp(p.Y, -my, my));
            Invalidate();
        }

        public void ResetView()
        {
            Zoom = 1f;
            Pan = new PointF(0, 0);
            Invalidate();
        }

        public (double x, double y) Norm(Point p)
        {
            var t = Target();
            return (Math.Clamp((p.X - t.X) / t.Width, 0, 1), Math.Clamp((p.Y - t.Y) / t.Height, 0, 1));
        }

        protected override bool IsInputKey(Keys keyData) => true;

        protected override void OnPaint(PaintEventArgs e)
        {
            e.Graphics.Clear(Color.Black);
            if (Image == null) return;
            e.Graphics.InterpolationMode = InterpolationMode.HighQualityBicubic;
            e.Graphics.PixelOffsetMode = PixelOffsetMode.HighQuality;
            e.Graphics.DrawImage(Image, Target());
            if (Touch is { } t)
            {
                e.Graphics.SmoothingMode = SmoothingMode.AntiAlias;
                var rad = TouchKind == 0 ? 16 : 24;
                var col = TouchKind == 0 ? Color.White : Color.FromArgb(0x7E, 0xE2, 0xA0);
                using var fill = new SolidBrush(Color.FromArgb(50, col));
                using var pen = new Pen(Color.FromArgb(200, col), TouchKind == 0 ? 2f : 3f);
                e.Graphics.FillEllipse(fill, t.X - rad, t.Y - rad, rad * 2, rad * 2);
                e.Graphics.DrawEllipse(pen, t.X - rad, t.Y - rad, rad * 2, rad * 2);
            }
        }
    }

    /// <summary>A small pill that floats over the screen and switches between touch and mouse mode. It can be dragged.</summary>
    private sealed class FloatBtn : Control
    {
        public string Label = "Touch mode";
        public bool On;
        public event Action? Toggled;
        private Point _grab;
        private bool _drag;

        public FloatBtn()
        {
            SetStyle(ControlStyles.AllPaintingInWmPaint | ControlStyles.UserPaint | ControlStyles.OptimizedDoubleBuffer, true);
            Size = new Size(140, 36);
            Cursor = Cursors.Hand;
            Font = Theme.Small;
            Visible = false;
            Resize += (_, _) => Round();
            Round();
        }

        private void Round()
        {
            using var gp = new GraphicsPath();
            var r = Height;
            gp.AddArc(0, 0, r, r, 90, 180);
            gp.AddArc(Width - r - 1, 0, r, r, 270, 180);
            gp.CloseFigure();
            Region = new Region(gp);
        }

        protected override void OnPaint(PaintEventArgs e)
        {
            var g = e.Graphics;
            g.SmoothingMode = SmoothingMode.AntiAlias;
            g.Clear(Color.FromArgb(0x26, 0x27, 0x28));
            using var dot = new SolidBrush(On ? Theme.Accent : Theme.Muted);
            g.FillEllipse(dot, 14, Height / 2 - 4, 8, 8);
            TextRenderer.DrawText(g, Label, Font, new Rectangle(28, 0, Width - 34, Height), Theme.Text, TextFormatFlags.VerticalCenter | TextFormatFlags.Left | TextFormatFlags.NoPadding);
        }

        protected override void OnMouseDown(MouseEventArgs e) { _grab = e.Location; _drag = false; base.OnMouseDown(e); }

        protected override void OnMouseMove(MouseEventArgs e)
        {
            if (e.Button == MouseButtons.Left && Parent != null)
            {
                if (Math.Abs(e.X - _grab.X) + Math.Abs(e.Y - _grab.Y) > 6) _drag = true;
                if (_drag)
                {
                    Left = Math.Clamp(Left + e.X - _grab.X, 0, Math.Max(0, Parent.Width - Width));
                    Top = Math.Clamp(Top + e.Y - _grab.Y, 0, Math.Max(0, Parent.Height - Height));
                }
            }
            base.OnMouseMove(e);
        }

        protected override void OnMouseUp(MouseEventArgs e)
        {
            if (!_drag && e.Button == MouseButtons.Left) Toggled?.Invoke();
            base.OnMouseUp(e);
        }
    }

    // PC to PC: a low level keyboard hook sends every key (Win, Alt+Tab and so on too) to the other PC while this window is in front.
    private delegate IntPtr HookProc(int code, IntPtr w, IntPtr l);
    [StructLayout(LayoutKind.Sequential)] private struct KbdHook { public uint vk; public uint sc; public uint flags; public uint time; public IntPtr extra; }
    [DllImport("user32.dll", SetLastError = true)] private static extern IntPtr SetWindowsHookEx(int id, HookProc proc, IntPtr mod, uint thread);
    [DllImport("user32.dll")] private static extern bool UnhookWindowsHookEx(IntPtr hook);
    [DllImport("user32.dll")] private static extern IntPtr CallNextHookEx(IntPtr hook, int code, IntPtr w, IntPtr l);
    [DllImport("user32.dll")] private static extern IntPtr GetForegroundWindow();
    [DllImport("kernel32.dll")] private static extern IntPtr GetModuleHandle(string? name);

    private readonly FloatBtn _float = new();
    private readonly HookProc _hookProc;
    private IntPtr _hook;
    private bool _pc;
    private bool _modeSet;
    private bool _floatPlaced;
    private readonly HashSet<uint> _keysDown = new();
    private readonly object _qLock = new();
    private readonly LinkedList<(string ep, (string, string)[] q, bool move)> _q = new();
    private readonly SemaphoreSlim _qSig = new(0);
    private Button? _backBtn, _homeBtn, _appsBtn, _pasteBtn, _kbBtn;

    // touch mode on a Windows PC: the pointer acts like a finger on a touch screen
    private enum Tc { None, Pending, Hold, Pan, Drag, Edge }
    private bool _remoteWin; // the other screen has a mouse pointer (a PC or a Pi): touch mode makes touch screen gestures from it
    private bool _raw; // the other screen takes real key presses
    private string _kind = ""; // windows, linux or android
    private bool _finger;
    private bool _adjust; // adjusting the view (zoom and move). The zoom stays when this is switched off.
    private Point _adjLast;
    private Button? _adjustBtn;
    private int _remoteW;
    private Tc _tc;
    private Point _tStart, _tLast;
    private DateTime _tAt;
    private double _tAccV, _tAccH;
    private int _tEdge;
    private readonly System.Windows.Forms.Timer _tTimer = new() { Interval = 50 };

    private readonly PhoneClient _c;
    private readonly string _name;
    private readonly ScreenView _view = new();
    private readonly Label _msg = new();
    private readonly Label _banner = new();
    private readonly Button _screenBtn;
    private readonly Button _qualityBtn;
    private readonly Button _fillBtn;
    private readonly CancellationTokenSource _cts = new();
    private int _quality = 2;
    private int _display;
    private int _displays = 1;
    private List<string> _names = new();
    private long _seq = -1;
    private int _reset;
    private DateTime _downAt;
    private Point _downPos;
    private bool _moved;
    private readonly System.Windows.Forms.Timer _typeTimer = new() { Interval = 90 };
    private string _typed = "";

    public RemoteForm(PhoneClient c, string name)
    {
        _c = c;
        _name = name;
        Text = "Remote control - " + name;
        Icon = Icon.ExtractAssociatedIcon(Application.ExecutablePath);
        ClientSize = new Size(1100, 700);
        MinimumSize = new Size(640, 420);
        StartPosition = FormStartPosition.CenterParent;
        KeyPreview = true;

        var bar = new FlowLayoutPanel { Dock = DockStyle.Top, Height = 52, Padding = new Padding(12, 8, 12, 0), BackColor = Theme.Surface, WrapContents = false };
        Button B(string t, Action a, bool primary = false)
        {
            var b = Theme.MakeButton(t, (_, _) => { a(); _view.Focus(); }, primary);
            b.TabStop = false;
            return b;
        }
        _hookProc = KeyHook;
        _backBtn = B("Back", () => Send("rc-key", ("k", "back")));
        _homeBtn = B("Home", () => Send("rc-key", ("k", "home")));
        _appsBtn = B("Apps", () => Send("rc-key", ("k", "recents")));
        _pasteBtn = B("Paste text", PasteText);
        bar.Controls.Add(_backBtn);
        bar.Controls.Add(_homeBtn);
        bar.Controls.Add(_appsBtn);
        bar.Controls.Add(_pasteBtn);
        _kbBtn = B("Keyboard", () => Combo((0x5B, true), (0x11, false), (0x4F, false)));
        _kbBtn.Visible = false;
        bar.Controls.Add(_kbBtn);
        _screenBtn = B("Screen 1", PickDisplay);
        _screenBtn.Visible = false;
        bar.Controls.Add(_screenBtn);
        _qualityBtn = B("Sharp", () => { _quality = (_quality + 2) % 3; _qualityBtn!.Text = QualityName(); });
        bar.Controls.Add(_qualityBtn);
        _adjustBtn = B("Adjust view", () =>
        {
            _adjust = !_adjust;
            if (_adjust) TouchCancel();
            UpdateAdjust();
        });
        bar.Controls.Add(_adjustBtn);
        _fillBtn = B("Fit", () => { _view.Fill = !_view.Fill; _fillBtn!.Text = _view.Fill ? "Fill" : "Fit"; _view.Invalidate(); });
        bar.Controls.Add(_fillBtn);
        bar.Controls.Add(B("Stop", () => { Send("rc-stop"); Close(); }));
        _qualityBtn.Text = QualityName();

        _banner.Dock = DockStyle.Top;
        _banner.Height = 0;
        _banner.ForeColor = Theme.Text;
        _banner.BackColor = Color.FromArgb(0x5A, 0x1E, 0x1E);
        _banner.Padding = new Padding(12, 6, 12, 6);
        _banner.AutoSize = false;

        _view.Dock = DockStyle.Fill;
        _view.MouseDown += (_, e) =>
        {
            _view.Focus();
            if (_adjust) { _adjLast = e.Location; return; }
            if (_pc) { MouseSend("down", e); return; }
            if (_remoteWin) { TouchDown(e); return; }
            if (_kind == "android") { FingerDown(e); return; }
            _downAt = DateTime.UtcNow; _downPos = e.Location; _moved = false;
        };
        _view.MouseMove += (_, e) =>
        {
            if (_adjust)
            {
                if (e.Button == MouseButtons.Left) { _view.MovePan(e.X - _adjLast.X, e.Y - _adjLast.Y); _adjLast = e.Location; }
                return;
            }
            if (_pc) { var (x, y) = _view.Norm(e.Location); Enqueue("rc-mouse", true, ("x", F(x)), ("y", F(y)), ("a", "move")); return; }
            if (_remoteWin) { TouchMove(e); return; }
            if (_kind == "android") { FingerMove(e); return; }
            if (e.Button != MouseButtons.None && (Math.Abs(e.X - _downPos.X) > 8 || Math.Abs(e.Y - _downPos.Y) > 8)) _moved = true;
        };
        _view.MouseDoubleClick += (_, e) => { if (_adjust) { _view.ResetView(); UpdateAdjust(); } };
        _view.MouseUp += (_, e) => { if (_adjust) return; if (_pc) MouseSend("up", e); else if (_remoteWin) TouchUp(e); else if (_kind == "android") FingerUp(e); else OnMouseUp(e); };
        _view.MouseWheel += (_, e) =>
        {
            if (_adjust) { _view.ZoomBy(e.Delta > 0 ? 1.2f : 1f / 1.2f, e.Location); return; }
            if (_pc) Enqueue("rc-scroll", false, ("dx", "0"), ("dy", Math.Clamp(-e.Delta / 120, -10, 10).ToString()));
            else if (_remoteWin && (ModifierKeys & Keys.Control) != 0)
            {
                // Ctrl + wheel = pinch to zoom
                Enqueue("rc-vkey", false, ("vk", "17"), ("sc", "0"), ("ext", "0"), ("a", "down"));
                Enqueue("rc-wheel", false, ("v", Math.Clamp(e.Delta, -240, 240).ToString()), ("h", "0"));
                Enqueue("rc-vkey", false, ("vk", "17"), ("sc", "0"), ("ext", "0"), ("a", "up"));
            }
            else if (_remoteWin)
            {
                At("move", "l", e.Location);
                Enqueue("rc-wheel", false, ("v", Math.Clamp(e.Delta, -480, 480).ToString()), ("h", "0"));
            }
            else Send("rc-scroll", ("dx", "0"), ("dy", (-Math.Sign(e.Delta) * 3).ToString()));
        };
        _view.KeyPress += (_, e) =>
        {
            if (_pc && _raw) { e.Handled = true; return; }
            if (e.KeyChar >= ' ' && e.KeyChar != 127) { _typed += e.KeyChar; _typeTimer.Stop(); _typeTimer.Start(); e.Handled = true; }
        };
        _view.KeyUp += (_, e) =>
        {
            if (!(_pc && _raw)) return;
            if (_hook == IntPtr.Zero) ForwardKey((uint)e.KeyValue, 0, IsExtended(e.KeyCode), true);
            e.Handled = true;
            e.SuppressKeyPress = true;
        };
        _view.KeyDown += (_, e) =>
        {
            if (_pc && _raw)
            {
                // the hook normally sends the keys; this is the fallback when the hook could not start
                if (_hook == IntPtr.Zero) ForwardKey((uint)e.KeyValue, 0, IsExtended(e.KeyCode), false);
                e.Handled = true;
                e.SuppressKeyPress = true;
                return;
            }
            if (e.Control && e.KeyCode == Keys.V) { PasteText(); e.Handled = true; e.SuppressKeyPress = true; return; }
            switch (e.KeyCode)
            {
                case Keys.Back: FlushTyped(); Send("rc-key", ("k", "backspace")); break;
                case Keys.Enter: FlushTyped(); Send("rc-key", ("k", "enter")); break;
                case Keys.Up: Send("rc-dpad", ("k", "up")); break;
                case Keys.Down: Send("rc-dpad", ("k", "down")); break;
                case Keys.Left: Send("rc-dpad", ("k", "left")); break;
                case Keys.Right: Send("rc-dpad", ("k", "right")); break;
                default: return;
            }
            e.Handled = true;
            e.SuppressKeyPress = true;
        };
        _typeTimer.Tick += (_, _) => FlushTyped();

        _msg.Text = "Connecting...";
        _msg.AutoSize = false;
        _msg.TextAlign = ContentAlignment.MiddleCenter;
        _msg.ForeColor = Theme.Text;
        _msg.BackColor = Color.Transparent;
        _msg.Dock = DockStyle.Fill;
        _view.Controls.Add(_msg);
        _float.Toggled += () => { SetMode(!_pc); _view.Focus(); };
        _view.Controls.Add(_float);
        _view.Resize += (_, _) =>
        {
            if (!_float.Visible) return;
            if (!_floatPlaced) { _floatPlaced = true; _float.Location = new Point(Math.Max(8, _view.Width - _float.Width - 16), 16); }
            _float.Left = Math.Clamp(_float.Left, 0, Math.Max(0, _view.Width - _float.Width));
            _float.Top = Math.Clamp(_float.Top, 0, Math.Max(0, _view.Height - _float.Height));
        };

        Controls.Add(_view);
        Controls.Add(_banner);
        Controls.Add(bar);
        Theme.Apply(this);
        _view.BackColor = Color.Black;
        _msg.ForeColor = Theme.Text;

        Load += (_, _) => { _ = FrameLoop(); _ = InfoLoop(); _ = PumpLoop(); _view.Focus(); };
        _tTimer.Tick += (_, _) => TouchTick();
        Deactivate += (_, _) => { ReleaseKeys(); TouchCancel(); };
        FormClosed += (_, _) => { var cl = _c; _ = Task.Run(async () => { try { await cl.RcPost("rc-cursor", CancellationToken.None, ("on", "1")); } catch { } }); TouchCancel(); _tTimer.Stop(); ReleaseKeys(); RemoveHook(); _cts.Cancel(); _typeTimer.Stop(); };
    }

    // ---- PC to PC: this PC's mouse and keyboard act as the other PC's

    private void SetMode(bool pc, bool force = false)
    {
        if (_pc == pc && !force) return;
        ReleaseKeys();
        _pc = pc;
        _float.Label = pc ? "Mouse mode" : "Touch mode";
        _float.On = pc;
        _float.Invalidate();
        _backBtn!.Visible = _homeBtn!.Visible = _appsBtn!.Visible = !(pc && _raw);
        _pasteBtn!.Text = pc && _raw ? "Send clipboard" : "Paste text";
        _kbBtn!.Visible = !pc && _kind == "windows";
        Enqueue("rc-cursor", false, ("on", pc ? "1" : "0")); // touch mode: no pointer picture on the other screen
        _reset++; // the picture is asked for again, with or without the other PC's pointer
        TouchCancel();
        if (pc && _raw) InstallHook(); else RemoveHook();
    }

    private void InstallHook()
    {
        if (_hook != IntPtr.Zero) return;
        _hook = SetWindowsHookEx(13, _hookProc, GetModuleHandle(null), 0);
        if (_hook == IntPtr.Zero) Note("Some keys (Windows key, Alt+Tab) cannot be sent from here.");
    }

    private void RemoveHook()
    {
        if (_hook == IntPtr.Zero) return;
        UnhookWindowsHookEx(_hook);
        _hook = IntPtr.Zero;
    }

    private IntPtr KeyHook(int code, IntPtr w, IntPtr l)
    {
        if (code >= 0 && _pc && GetForegroundWindow() == Handle)
        {
            var k = Marshal.PtrToStructure<KbdHook>(l);
            if ((k.flags & 0x10) == 0) // not a key made by a program
            {
                var m = (int)w;
                ForwardKey(k.vk, k.sc, (k.flags & 1) != 0, m == 0x101 || m == 0x105);
                return (IntPtr)1;
            }
        }
        return CallNextHookEx(_hook, code, w, l);
    }

    private static bool IsExtended(Keys k) => k is Keys.Up or Keys.Down or Keys.Left or Keys.Right or Keys.Insert or Keys.Delete or Keys.Home or Keys.End
        or Keys.PageUp or Keys.PageDown or Keys.RControlKey or Keys.RMenu or Keys.Divide or Keys.NumLock or Keys.LWin or Keys.RWin;

    private void ForwardKey(uint vk, uint sc, bool ext, bool up)
    {
        lock (_keysDown) { if (up) _keysDown.Remove(vk | (ext ? 0x1000u : 0)); else _keysDown.Add(vk | (ext ? 0x1000u : 0)); }
        Enqueue("rc-vkey", false, ("vk", vk.ToString()), ("sc", sc.ToString()), ("ext", ext ? "1" : "0"), ("a", up ? "up" : "down"));
    }

    /// <summary>Lets go of every key still held, so nothing stays stuck on the other PC.</summary>
    private void ReleaseKeys()
    {
        uint[] held;
        lock (_keysDown) { held = _keysDown.ToArray(); _keysDown.Clear(); }
        foreach (var h in held)
            Enqueue("rc-vkey", false, ("vk", (h & 0xFF).ToString()), ("sc", "0"), ("ext", (h & 0x1000) != 0 ? "1" : "0"), ("a", "up"));
    }

    private void MouseSend(string act, MouseEventArgs e)
    {
        var b = e.Button == MouseButtons.Right ? "r" : e.Button == MouseButtons.Middle ? "m" : e.Button == MouseButtons.Left ? "l" : "";
        if (b.Length == 0) return;
        var (x, y) = _view.Norm(e.Location);
        Enqueue("rc-mouse", false, ("x", F(x)), ("y", F(y)), ("a", act), ("b", b));
    }

    /// <summary>Input goes out in the order it happened. Pointer moves that are still waiting are merged into the newest one.</summary>
    private void Enqueue(string ep, bool move, params (string, string)[] q)
    {
        lock (_qLock)
        {
            if (move && _q.Last is { Value.move: true } last) { last.Value = (ep, q, true); return; }
            _q.AddLast((ep, q, move));
        }
        _qSig.Release();
    }

    private async Task PumpLoop()
    {
        while (!_cts.IsCancellationRequested)
        {
            try { await _qSig.WaitAsync(_cts.Token); }
            catch (Exception) { return; }
            (string ep, (string, string)[] q, bool move) it;
            lock (_qLock) { it = _q.First!.Value; _q.RemoveFirst(); }
            try { await _c.RcPost(it.ep, _cts.Token, it.q); }
            catch (Exception e) when (!_cts.IsCancellationRequested) { Note(e is PhoneException pe && pe.Status == 409 ? "Control is OFF on " + _name + "." : e.Message); }
        }
    }

    // ---- touch mode on a Windows PC (like a touch screen: tap, hold for the right-click menu, hold and drag to highlight, drag to scroll)

    private const int HoldMs = 500;

    private void Combo(params (uint vk, bool ext)[] keys)
    {
        foreach (var k in keys) Enqueue("rc-vkey", false, ("vk", k.vk.ToString()), ("sc", "0"), ("ext", k.ext ? "1" : "0"), ("a", "down"));
        foreach (var k in keys.Reverse()) Enqueue("rc-vkey", false, ("vk", k.vk.ToString()), ("sc", "0"), ("ext", k.ext ? "1" : "0"), ("a", "up"));
    }

    private void At(string act, string b, Point p)
    {
        var (x, y) = _view.Norm(p);
        Enqueue("rc-mouse", false, ("x", F(x)), ("y", F(y)), ("a", act), ("b", b));
    }

    private void TouchDown(MouseEventArgs e)
    {
        if (e.Button == MouseButtons.Right) { At("down", "r", e.Location); At("up", "r", e.Location); return; }
        if (e.Button != MouseButtons.Left) return;
        _tc = Tc.Pending;
        _tStart = _tLast = e.Location;
        _tAt = DateTime.UtcNow;
        _tAccV = _tAccH = 0;
        _tEdge = _kind != "windows" ? 0 : e.X < 14 ? -1 : e.X > _view.Width - 14 ? 1 : 0;
        _view.Touch = e.Location;
        _view.TouchKind = 0;
        _view.Invalidate();
        _tTimer.Start();
    }

    private void TouchTick()
    {
        if (_tc == Tc.Pending && (DateTime.UtcNow - _tAt).TotalMilliseconds >= HoldMs)
        {
            _tc = Tc.Hold;
            _view.TouchKind = 1;
            _view.Invalidate();
        }
        if (_tc == Tc.None) _tTimer.Stop();
    }

    private void TouchMove(MouseEventArgs e)
    {
        if (_tc == Tc.None || (e.Button & MouseButtons.Left) == 0) return;
        var far = Math.Abs(e.X - _tStart.X) > 8 || Math.Abs(e.Y - _tStart.Y) > 8;
        if (_tc == Tc.Pending && far)
        {
            _tc = _tEdge != 0 ? Tc.Edge : Tc.Pan;
            if (_tc == Tc.Pan) At("move", "l", _tStart); // the wheel acts under the pointer: put it where the finger went down
            _view.Touch = null;
            _view.Invalidate();
        }
        else if (_tc == Tc.Hold && far)
        {
            // hold and then drag: press the left button where the finger went down and drag (highlights text, moves things)
            _tc = Tc.Drag;
            _view.TouchKind = 2;
            At("down", "l", _tStart);
        }
        switch (_tc)
        {
            case Tc.Pan:
            {
                var tw = _view.Target().Width;
                var scale = _remoteW > 0 && tw > 1 ? _remoteW / tw : 1.0;
                _tAccV += (e.Y - _tLast.Y) * scale * 1.5;
                _tAccH -= (e.X - _tLast.X) * scale * 1.5;
                _tLast = e.Location;
                var v = (int)_tAccV;
                var h = (int)_tAccH;
                if (Math.Abs(v) >= 10 || Math.Abs(h) >= 10)
                {
                    _tAccV -= v;
                    _tAccH -= h;
                    Enqueue("rc-wheel", false, ("v", v.ToString()), ("h", h.ToString()));
                }
                break;
            }
            case Tc.Drag:
            {
                _view.Touch = e.Location;
                _view.Invalidate();
                var (x, y) = _view.Norm(e.Location);
                Enqueue("rc-mouse", true, ("x", F(x)), ("y", F(y)), ("a", "move"));
                break;
            }
        }
    }

    private void TouchUp(MouseEventArgs e)
    {
        if (e.Button != MouseButtons.Left || _tc == Tc.None) return;
        var was = _tc;
        _tc = Tc.None;
        _view.Touch = null;
        _view.Invalidate();
        switch (was)
        {
            case Tc.Pending:
                At("down", "l", _tStart);
                At("up", "l", _tStart);
                break;
            case Tc.Hold: // a long press opens the right-click menu
                At("down", "r", _tStart);
                At("up", "r", _tStart);
                break;
            case Tc.Drag:
                At("up", "l", e.Location);
                break;
            case Tc.Edge:
                if (_tEdge < 0 && e.X - _tStart.X > 60) Combo((0x5B, true), (0x09, false)); // from the left edge: all windows
                else if (_tEdge > 0 && _tStart.X - e.X > 60) Combo((0x5B, true), (0x41, false)); // from the right edge: quick settings
                break;
        }
    }

    // ---- touch mode on an Android screen: the pointer is a real finger there (press, move, lift)

    private void FingerDown(MouseEventArgs e)
    {
        if (e.Button == MouseButtons.Right)
        {
            var (x, y) = _view.Norm(e.Location);
            Send("rc-tap", ("x", F(x)), ("y", F(y)), ("ms", "700")); // a long press
            return;
        }
        if (e.Button != MouseButtons.Left) return;
        _finger = true;
        At("down", "l", e.Location);
        _view.Touch = e.Location;
        _view.TouchKind = 0;
        _view.Invalidate();
    }

    private void FingerMove(MouseEventArgs e)
    {
        if (!_finger || (e.Button & MouseButtons.Left) == 0) return;
        var (x, y) = _view.Norm(e.Location);
        Enqueue("rc-mouse", true, ("x", F(x)), ("y", F(y)), ("a", "move"), ("b", "l"));
        _view.Touch = e.Location;
        _view.Invalidate();
    }

    private void FingerUp(MouseEventArgs e)
    {
        if (!_finger || e.Button != MouseButtons.Left) return;
        _finger = false;
        At("up", "l", e.Location);
        _view.Touch = null;
        _view.Invalidate();
    }

    private void UpdateAdjust()
    {
        _adjustBtn!.Text = _adjust ? "Done" : (_view.Zoom > 1.01f ? $"Adjust view ({_view.Zoom:0.0}x)" : "Adjust view");
        _view.Cursor = _adjust ? Cursors.SizeAll : Cursors.Default;
        if (_adjust) Note("Adjust view: scroll the wheel to zoom, drag to move the picture. Press Done to control the screen again.");
        else if (_banner.Text.StartsWith("Adjust view")) Note("");
        _view.Focus();
    }

    private void TouchCancel()
    {
        if (_tc == Tc.Drag) At("up", "l", _tLast);
        if (_finger) { _finger = false; At("up", "l", _view.Touch ?? new Point(0, 0)); }
        _tc = Tc.None;
        _view.Touch = null;
        _view.Invalidate();
    }

    private void PlaceFloat()
    {
        if (_floatPlaced) return;
        _floatPlaced = true;
        _float.Location = new Point(Math.Max(8, _view.Width - _float.Width - 16), 16);
    }

    private string QualityName() => _quality switch { 0 => "Fast", 1 => "Normal", _ => "Sharp" };

    private static string F(double v) => v.ToString("0.####", CultureInfo.InvariantCulture);

    private void Send(string ep, params (string, string)[] q)
    {
        _ = Task.Run(async () =>
        {
            try { await _c.RcPost(ep, _cts.Token, q); }
            catch (Exception e) when (!_cts.IsCancellationRequested) { Note(e is PhoneException pe && pe.Status == 409 ? "Touch control is OFF on " + _name + "." : e.Message); }
        });
    }

    private void Note(string t)
    {
        if (IsDisposed) return;
        BeginInvoke(() =>
        {
            _banner.Text = t;
            _banner.Height = t.Length == 0 ? 0 : 32;
        });
    }

    private void OnMouseUp(MouseEventArgs e)
    {
        var ms = (long)(DateTime.UtcNow - _downAt).TotalMilliseconds;
        var (x1, y1) = _view.Norm(_downPos);
        var (x2, y2) = _view.Norm(e.Location);
        if (_moved)
        {
            Send("rc-swipe", ("x1", F(x1)), ("y1", F(y1)), ("x2", F(x2)), ("y2", F(y2)), ("ms", Math.Clamp(ms, 80, 2500).ToString()));
        }
        else
        {
            // right click = long press (a right click on another PC)
            var press = e.Button == MouseButtons.Right ? Math.Max(ms, 600) : Math.Min(ms, 400);
            Send("rc-tap", ("x", F(x1)), ("y", F(y1)), ("ms", Math.Max(50, press).ToString()));
        }
    }

    private void FlushTyped()
    {
        _typeTimer.Stop();
        if (_typed.Length == 0) return;
        var t = _typed;
        _typed = "";
        Send("rc-text", ("t", t));
    }

    private void PasteText()
    {
        try
        {
            if (Clipboard.ContainsText()) Send("rc-text", ("t", Clipboard.GetText()));
        }
        catch
        {
        }
    }

    private void PickDisplay()
    {
        var m = new ContextMenuStrip();
        for (var i = 0; i < _displays; i++)
        {
            var n = i;
            var label = (i < _names.Count ? _names[i] : "Display " + (i + 1)) + (i == _display ? "  (now)" : "");
            m.Items.Add(label, null, (_, _) =>
            {
                _display = n;
                _ = Task.Run(async () =>
                {
                    try { await _c.RcPost("rc-display", _cts.Token, ("i", n.ToString())); _reset++; }
                    catch (Exception e) when (!_cts.IsCancellationRequested) { Note(e.Message); }
                });
                _screenBtn.Text = "Screen " + (n + 1);
            });
        }
        Theme.StyleMenu(m);
        m.Show(_screenBtn, new Point(0, _screenBtn.Height));
    }

    private async Task InfoLoop()
    {
        while (!_cts.IsCancellationRequested)
        {
            try
            {
                var i = await _c.RcInfo(_cts.Token);
                var input = !i.TryGetProperty("input", out var ip) || ip.ValueKind != JsonValueKind.False;
                var displays = i.TryGetProperty("displays", out var dp) && dp.TryGetInt32(out var dv) ? Math.Max(1, dv) : 1;
                var remoteW = i.TryGetProperty("w", out var rw) && rw.TryGetInt32(out var rwv) ? rwv : 0;
                var plat = i.TryGetProperty("platform", out var pf) ? pf.GetString() ?? "" : "";
                var display = i.TryGetProperty("display", out var cp) && cp.TryGetInt32(out var cv) ? cv : 0;
                var names = new List<string>();
                if (i.TryGetProperty("names", out var np) && np.ValueKind == JsonValueKind.Array)
                    foreach (var n in np.EnumerateArray()) names.Add(n.GetString() ?? "");
                if (!IsDisposed)
                    BeginInvoke(() =>
                    {
                        _displays = displays;
                        _display = display;
                        _names = names;
                        _screenBtn.Visible = displays > 1;
                        var known = plat is "windows" or "linux" or "android";
                        _float.Visible = known;
                        _kind = plat;
                        _remoteWin = plat is "windows" or "linux";
                        _raw = _remoteWin;
                        _remoteW = remoteW;
                        _kbBtn!.Visible = plat == "windows" && !_pc;
                        if (known && !_modeSet) { _modeSet = true; SetMode(_raw, true); PlaceFloat(); }
                        _screenBtn.Text = $"Screen {display + 1}/{displays}";
                        if (!input) Note("View only: touch control is OFF on " + _name + ". Turn it on there (Shadow Explorer > Home > Remote control).");
                        else if (_banner.Height > 0 && _banner.Text.StartsWith("View only")) Note("");
                    });
            }
            catch (Exception) when (_cts.IsCancellationRequested) { return; }
            catch (Exception) { }
            try { await Task.Delay(4000, _cts.Token); } catch { return; }
        }
    }

    private async Task FrameLoop()
    {
        try { await _c.RcPost("rc-request", _cts.Token); } catch (Exception) { }
        var seenReset = _reset;
        while (!_cts.IsCancellationRequested)
        {
            try
            {
                if (seenReset != _reset) { seenReset = _reset; _seq = -1; }
                var (w, q) = _quality switch { 0 => (720, 55), 1 => (1280, 70), _ => (1920, 80) };
                var (seq, jpg) = await _c.RcFrame(w, q, _seq, _cts.Token, _pc || !_remoteWin);
                if (jpg != null)
                {
                    using var ms = new MemoryStream(jpg);
                    var bmp = new Bitmap(ms);
                    _seq = seq;
                    if (IsDisposed) { bmp.Dispose(); return; }
                    BeginInvoke(() =>
                    {
                        var old = _view.Image;
                        _view.Image = bmp;
                        _msg.Visible = false;
                        _view.Invalidate();
                        old?.Dispose();
                    });
                    await Task.Delay(40, _cts.Token);
                }
                else
                {
                    _seq = seq;
                    await Task.Delay(100, _cts.Token);
                }
            }
            catch (Exception) when (_cts.IsCancellationRequested) { return; }
            catch (Exception e)
            {
                if (e is PhoneException { Status: 409 }) _seq = -1;
                if (!IsDisposed) BeginInvoke(() => { _msg.Text = e.Message; _msg.Visible = _view.Image == null; });
                try { await Task.Delay(1500, _cts.Token); } catch { return; }
            }
        }
    }
}
