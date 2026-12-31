using System.Drawing;
using System.Drawing.Drawing2D;
using System.Globalization;
using System.Text.Json;

namespace ShadowExplorer;

/// <summary>Sees and controls the screen of a paired device (phone, box, Pi or another PC) from this PC.</summary>
public sealed class RemoteForm : Form
{
    private sealed class ScreenView : Control
    {
        public Bitmap? Image;
        public bool Fill;

        public ScreenView()
        {
            SetStyle(ControlStyles.AllPaintingInWmPaint | ControlStyles.UserPaint | ControlStyles.OptimizedDoubleBuffer | ControlStyles.Selectable, true);
            TabStop = true;
            BackColor = Color.Black;
        }

        public RectangleF Target()
        {
            if (Image == null || Width < 2 || Height < 2) return new RectangleF(0, 0, Math.Max(1, Width), Math.Max(1, Height));
            if (Fill) return new RectangleF(0, 0, Width, Height);
            var r = Image.Width / (float)Image.Height;
            float w = Width;
            float h = Width / r;
            if (h > Height) { h = Height; w = Height * r; }
            return new RectangleF((Width - w) / 2, (Height - h) / 2, w, h);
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
        }
    }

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
        bar.Controls.Add(B("Back", () => Send("rc-key", ("k", "back"))));
        bar.Controls.Add(B("Home", () => Send("rc-key", ("k", "home"))));
        bar.Controls.Add(B("Apps", () => Send("rc-key", ("k", "recents"))));
        bar.Controls.Add(B("Paste text", PasteText));
        _screenBtn = B("Screen 1", PickDisplay);
        _screenBtn.Visible = false;
        bar.Controls.Add(_screenBtn);
        _qualityBtn = B("Sharp", () => { _quality = (_quality + 2) % 3; _qualityBtn!.Text = QualityName(); });
        bar.Controls.Add(_qualityBtn);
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
        _view.MouseDown += (_, e) => { _view.Focus(); _downAt = DateTime.UtcNow; _downPos = e.Location; _moved = false; };
        _view.MouseMove += (_, e) =>
        {
            if (e.Button != MouseButtons.None && (Math.Abs(e.X - _downPos.X) > 8 || Math.Abs(e.Y - _downPos.Y) > 8)) _moved = true;
        };
        _view.MouseUp += (_, e) => OnMouseUp(e);
        _view.MouseWheel += (_, e) => Send("rc-scroll", ("dx", "0"), ("dy", (-Math.Sign(e.Delta) * 3).ToString()));
        _view.KeyPress += (_, e) =>
        {
            if (e.KeyChar >= ' ' && e.KeyChar != 127) { _typed += e.KeyChar; _typeTimer.Stop(); _typeTimer.Start(); e.Handled = true; }
        };
        _view.KeyDown += (_, e) =>
        {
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

        Controls.Add(_view);
        Controls.Add(_banner);
        Controls.Add(bar);
        Theme.Apply(this);
        _view.BackColor = Color.Black;
        _msg.ForeColor = Theme.Text;

        Load += (_, _) => { _ = FrameLoop(); _ = InfoLoop(); _view.Focus(); };
        FormClosed += (_, _) => { _cts.Cancel(); _typeTimer.Stop(); };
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
                var (seq, jpg) = await _c.RcFrame(w, q, _seq, _cts.Token);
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
