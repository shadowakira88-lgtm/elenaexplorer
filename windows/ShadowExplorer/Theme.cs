using System.Drawing;
using System.Drawing.Drawing2D;
using System.Runtime.InteropServices;

namespace ShadowExplorer;

/// <summary>The same quiet graphite look as the Android app: one neutral ramp, off-white text, a single green accent.</summary>
internal static class Theme
{
    public static readonly Color Bg = Color.FromArgb(0x13, 0x14, 0x15);
    public static readonly Color Surface = Color.FromArgb(0x1B, 0x1C, 0x1D);
    public static readonly Color Raised = Color.FromArgb(0x26, 0x27, 0x28);
    public static readonly Color Hover = Color.FromArgb(0x30, 0x31, 0x33);
    public static readonly Color Line = Color.FromArgb(0x2E, 0x2F, 0x30);
    public static readonly Color Text = Color.FromArgb(0xE9, 0xE9, 0xE6);
    public static readonly Color Muted = Color.FromArgb(0x9A, 0x9A, 0x95);
    public static readonly Color Accent = Color.FromArgb(0x7E, 0xE2, 0xA0);
    public static readonly Color Error = Color.FromArgb(0xFF, 0x8A, 0x80);

    public static Font Body => new("Segoe UI", 10f);
    public static Font Small => new("Segoe UI", 9f);
    public static Font Title => new("Segoe UI Semibold", 18f);

    [DllImport("dwmapi.dll")]
    private static extern int DwmSetWindowAttribute(IntPtr hwnd, int attr, ref int value, int size);

    private static int Bgr(Color c) => c.R | (c.G << 8) | (c.B << 16);

    private static void DarkTitleBar(IntPtr h)
    {
        try
        {
            var on = 1;
            if (DwmSetWindowAttribute(h, 20, ref on, 4) != 0) DwmSetWindowAttribute(h, 19, ref on, 4);
            var cap = Bgr(Bg);
            DwmSetWindowAttribute(h, 35, ref cap, 4); // caption colour, Windows 11
            var txt = Bgr(Text);
            DwmSetWindowAttribute(h, 36, ref txt, 4);
        }
        catch
        {
        }
    }

    /// <summary>Colours the window, its title bar and every control inside it.</summary>
    public static void Apply(Form f)
    {
        f.BackColor = Bg;
        f.ForeColor = Text;
        f.Font = Body;
        if (f.IsHandleCreated) DarkTitleBar(f.Handle);
        f.HandleCreated += (_, _) => DarkTitleBar(f.Handle);
        Style(f);
    }

    public static Button MakeButton(string text, EventHandler click, bool primary)
    {
        var b = new Button { Text = text, Tag = primary ? "primary" : null, AutoSize = true, Margin = new Padding(0, 0, 8, 8) };
        b.Click += click;
        StyleButton(b);
        return b;
    }

    private static void StyleButton(Button b)
    {
        var primary = b.Tag as string == "primary" || b.DialogResult == DialogResult.OK;
        b.AutoSizeMode = AutoSizeMode.GrowAndShrink;
        b.Padding = new Padding(14, 5, 14, 5);
        b.MinimumSize = new Size(0, 34);
        b.FlatStyle = FlatStyle.Flat;
        b.UseVisualStyleBackColor = false;
        b.Cursor = Cursors.Hand;
        b.Font = Body;
        b.FlatAppearance.BorderSize = primary ? 0 : 1;
        b.FlatAppearance.BorderColor = Line;
        b.BackColor = primary ? Text : Raised;
        b.ForeColor = primary ? Bg : Text;
        b.FlatAppearance.MouseOverBackColor = primary ? Color.White : Hover;
        b.FlatAppearance.MouseDownBackColor = primary ? Color.FromArgb(0xCF, 0xCF, 0xCC) : Line;
        Round(b, 8);
    }

    /// <summary>Rounded corners that follow the control's size.</summary>
    public static void Round(Control c, int r)
    {
        void Set()
        {
            if (c.Width < 4 || c.Height < 4) return;
            using var p = new GraphicsPath();
            var d = r * 2;
            p.AddArc(0, 0, d, d, 180, 90);
            p.AddArc(c.Width - d - 1, 0, d, d, 270, 90);
            p.AddArc(c.Width - d - 1, c.Height - d - 1, d, d, 0, 90);
            p.AddArc(0, c.Height - d - 1, d, d, 90, 90);
            p.CloseFigure();
            c.Region = new Region(p);
        }
        c.SizeChanged += (_, _) => Set();
        Set();
    }

    public static void Style(Control root)
    {
        foreach (Control c in root.Controls)
        {
            switch (c)
            {
                case Button b:
                    StyleButton(b);
                    break;
                case TextBox t:
                    t.BackColor = Surface;
                    t.ForeColor = Text;
                    t.BorderStyle = BorderStyle.FixedSingle;
                    break;
                case NumericUpDown n:
                    n.BackColor = Surface;
                    n.ForeColor = Text;
                    n.BorderStyle = BorderStyle.FixedSingle;
                    break;
                case ListBox lb:
                    StyleListBox(lb);
                    break;
                case ListView lv:
                    break; // styled by StyleList
                case CheckBox cb:
                    cb.ForeColor = Text;
                    cb.BackColor = Color.Transparent;
                    break;
                case Label l:
                    if (l.ForeColor.ToArgb() == Color.FromArgb(184, 196, 214).ToArgb()) l.ForeColor = Muted;
                    else if (l.ForeColor.ToArgb() == Color.FromArgb(90, 168, 255).ToArgb()) l.ForeColor = Text;
                    break;
            }
            if (c.HasChildren) Style(c);
        }
    }

    private static void StyleListBox(ListBox lb)
    {
        lb.BackColor = Surface;
        lb.ForeColor = Text;
        lb.BorderStyle = BorderStyle.None;
        lb.DrawMode = DrawMode.OwnerDrawFixed;
        lb.ItemHeight = 32;
        lb.DrawItem += (s, e) =>
        {
            if (e.Index < 0) return;
            var sel = (e.State & DrawItemState.Selected) != 0;
            using (var br = new SolidBrush(sel ? Raised : Surface)) e.Graphics.FillRectangle(br, e.Bounds);
            if (sel) using (var br = new SolidBrush(Accent)) e.Graphics.FillRectangle(br, e.Bounds.X, e.Bounds.Y + 6, 3, e.Bounds.Height - 12);
            var item = lb.Items[e.Index];
            var txt = lb.GetItemText(item);
            TextRenderer.DrawText(e.Graphics, txt, Body, new Rectangle(e.Bounds.X + 12, e.Bounds.Y, e.Bounds.Width - 16, e.Bounds.Height), Text,
                TextFormatFlags.VerticalCenter | TextFormatFlags.EndEllipsis | TextFormatFlags.NoPrefix);
        };
    }

    /// <summary>A quiet table: no grid, a hairline under each row, the selected row one step lighter with a green edge.
    /// [weights] share the width between the columns; [statusCol] gets a coloured dot (green when the text starts with Online).</summary>
    public static void StyleList(ListView lv, double[] weights, int statusCol = -1, int rowHeight = 44)
    {
        lv.OwnerDraw = true;
        lv.BackColor = Bg;
        lv.ForeColor = Text;
        lv.BorderStyle = BorderStyle.None;
        lv.FullRowSelect = true;
        lv.GridLines = false;
        lv.HeaderStyle = ColumnHeaderStyle.Nonclickable;
        lv.Font = Body;
        lv.SmallImageList = new ImageList { ImageSize = new Size(1, rowHeight) };
        typeof(Control).GetProperty("DoubleBuffered", System.Reflection.BindingFlags.Instance | System.Reflection.BindingFlags.NonPublic)?.SetValue(lv, true);
        lv.DrawColumnHeader += (s, e) =>
        {
            using (var br = new SolidBrush(Bg)) e.Graphics.FillRectangle(br, e.Bounds);
            using (var pen = new Pen(Line)) e.Graphics.DrawLine(pen, e.Bounds.Left, e.Bounds.Bottom - 1, e.Bounds.Right, e.Bounds.Bottom - 1);
            TextRenderer.DrawText(e.Graphics, e.Header?.Text ?? "", Small, new Rectangle(e.Bounds.X + 12, e.Bounds.Y, e.Bounds.Width - 12, e.Bounds.Height), Muted,
                TextFormatFlags.VerticalCenter | TextFormatFlags.EndEllipsis | TextFormatFlags.NoPrefix);
        };
        lv.DrawItem += (s, e) => { };
        lv.DrawSubItem += (s, e) =>
        {
            var sel = e.Item?.Selected == true;
            var g = e.Graphics;
            using (var br = new SolidBrush(sel ? Raised : Bg)) g.FillRectangle(br, e.Bounds);
            using (var pen = new Pen(Line)) g.DrawLine(pen, e.Bounds.Left, e.Bounds.Bottom - 1, e.Bounds.Right, e.Bounds.Bottom - 1);
            if (sel && e.ColumnIndex == 0) using (var br = new SolidBrush(Accent)) g.FillRectangle(br, e.Bounds.X, e.Bounds.Y + 8, 3, e.Bounds.Height - 17);
            var text = e.SubItem?.Text ?? "";
            var x = e.Bounds.X + 12;
            var col = e.ColumnIndex == 0 ? Text : Muted;
            if (e.ColumnIndex == statusCol)
            {
                var ok = text.StartsWith("Online", StringComparison.OrdinalIgnoreCase);
                var bad = text.StartsWith("Not", StringComparison.OrdinalIgnoreCase);
                var dot = ok ? Accent : bad ? Error : Muted;
                using (var br = new SolidBrush(dot)) { g.SmoothingMode = SmoothingMode.AntiAlias; g.FillEllipse(br, x, e.Bounds.Y + (e.Bounds.Height - 8) / 2, 8, 8); }
                x += 18;
                col = Text;
            }
            TextRenderer.DrawText(g, text, Body, new Rectangle(x, e.Bounds.Y, e.Bounds.Right - x - 6, e.Bounds.Height), col,
                TextFormatFlags.VerticalCenter | TextFormatFlags.EndEllipsis | TextFormatFlags.NoPrefix | TextFormatFlags.SingleLine);
        };
        void Fit()
        {
            var total = Math.Max(200, lv.ClientSize.Width);
            var sum = weights.Sum();
            var used = 0;
            for (var i = 0; i < lv.Columns.Count && i < weights.Length; i++)
            {
                var w = i == lv.Columns.Count - 1 ? total - used : (int)(total * weights[i] / sum);
                lv.Columns[i].Width = w;
                used += w;
            }
        }
        lv.SizeChanged += (_, _) => Fit();
        lv.HandleCreated += (_, _) => Fit();
        Fit();
    }

    /// <summary>Right-click menu of the tray icon in the same colours.</summary>
    public sealed class DarkMenuColors : ProfessionalColorTable
    {
        public override Color ToolStripDropDownBackground => Surface;
        public override Color MenuBorder => Line;
        public override Color MenuItemBorder => Raised;
        public override Color MenuItemSelected => Raised;
        public override Color ImageMarginGradientBegin => Surface;
        public override Color ImageMarginGradientMiddle => Surface;
        public override Color ImageMarginGradientEnd => Surface;
    }

    public static void StyleMenu(ContextMenuStrip m)
    {
        m.Renderer = new ToolStripProfessionalRenderer(new DarkMenuColors()) { RoundedEdges = false };
        m.BackColor = Surface;
        m.ForeColor = Text;
        m.Font = Body;
        foreach (ToolStripItem i in m.Items) { i.ForeColor = Text; i.BackColor = Surface; }
    }
}
