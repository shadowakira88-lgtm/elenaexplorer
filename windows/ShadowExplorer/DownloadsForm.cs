using System.Drawing;
using System.Text.Json.Nodes;

namespace ShadowExplorer;

/// <summary>Files this PC is downloading because a paired phone (Shadow Browser) asked for it.</summary>
public sealed class DownloadsForm : Form
{
    private readonly ListView _list = new();
    private readonly System.Windows.Forms.Timer _timer = new();

    public DownloadsForm()
    {
        Text = "Downloads for paired phones";
        Icon = Icon.ExtractAssociatedIcon(Application.ExecutablePath);
        ClientSize = new Size(820, 420);
        MinimumSize = new Size(560, 300);
        StartPosition = FormStartPosition.CenterParent;
        BackColor = Color.FromArgb(11, 18, 32);
        ForeColor = Color.White;
        Font = new Font("Segoe UI", 10f);

        _list.View = View.Details;
        _list.FullRowSelect = true;
        _list.MultiSelect = false;
        _list.HideSelection = false;
        _list.BackColor = Color.FromArgb(20, 30, 50);
        _list.ForeColor = Color.White;
        _list.BorderStyle = BorderStyle.None;
        _list.Columns.Add("File", 300);
        _list.Columns.Add("From", 110);
        _list.Columns.Add("Status", 380);
        _list.Location = new Point(12, 12);
        _list.Size = new Size(ClientSize.Width - 24, ClientSize.Height - 70);
        _list.Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right | AnchorStyles.Bottom;

        var bar = new FlowLayoutPanel
        {
            Location = new Point(12, ClientSize.Height - 50),
            Size = new Size(ClientSize.Width - 24, 42),
            Anchor = AnchorStyles.Left | AnchorStyles.Right | AnchorStyles.Bottom,
        };
        bar.Controls.Add(Btn("Pause", (_, _) => Act(id => RemoteDl.Pause(id))));
        bar.Controls.Add(Btn("Resume", (_, _) => Act(id => RemoteDl.Resume(id))));
        bar.Controls.Add(Btn("Cancel / remove", (_, _) => Act(id => RemoteDl.Cancel(id))));
        bar.Controls.Add(Btn("Clear finished", (_, _) => { RemoteDl.ClearFinished(); Fill(); }));
        Controls.AddRange(new Control[] { _list, bar });

        _timer.Interval = 1000;
        _timer.Tick += (_, _) => Fill();
        Load += (_, _) => { Fill(); _timer.Start(); };
        FormClosed += (_, _) => _timer.Stop();
    }

    private static Button Btn(string text, EventHandler click)
    {
        var b = new Button
        {
            Text = text,
            AutoSize = true,
            Padding = new Padding(10, 4, 10, 4),
            FlatStyle = FlatStyle.Flat,
            BackColor = Color.FromArgb(30, 45, 70),
            ForeColor = Color.White,
        };
        b.Click += click;
        return b;
    }

    private void Act(Action<string> a)
    {
        if (_list.SelectedItems.Count == 0) return;
        var id = _list.SelectedItems[0].Tag as string;
        if (id == null) return;
        try { a(id); } catch (Exception e) { MessageBox.Show(e.Message, "Shadow Explorer"); }
        Fill();
    }

    private static string Size(long b) => b switch
    {
        < 1024 => b + " B",
        < 1024 * 1024 => (b / 1024.0).ToString("0.0") + " KB",
        < 1024L * 1024 * 1024 => (b / 1048576.0).ToString("0.0") + " MB",
        _ => (b / 1073741824.0).ToString("0.00") + " GB",
    };

    private void Fill()
    {
        var sel = _list.SelectedItems.Count > 0 ? _list.SelectedItems[0].Tag as string : null;
        _list.BeginUpdate();
        _list.Items.Clear();
        foreach (var n in RemoteDl.ListJson())
        {
            if (n is not JsonObject j) continue;
            var st = j["st"]?.GetValue<string>() ?? "";
            var done = j["done"]?.GetValue<long>() ?? 0;
            var total = j["total"]?.GetValue<long>() ?? 0;
            var speed = j["speed"]?.GetValue<long>() ?? 0;
            var path = j["path"]?.GetValue<string>();
            var name = !string.IsNullOrEmpty(path) ? System.IO.Path.GetFileName(path)
                : j["name"]?.GetValue<string>() ?? j["title"]?.GetValue<string>() ?? "";
            var text = st switch
            {
                "queued" => "Waiting to start",
                "running" => Size(done) + (total > 0 ? $" of {Size(total)} ({done * 100 / total}%)" : "") + (speed > 0 ? "  -  " + Size(speed) + "/s" : ""),
                "waiting" => j["note"]?.GetValue<string>() ?? "Waiting",
                "paused" => "Paused at " + Size(done),
                "done" => "Saved  -  " + Size(total),
                _ => j["err"]?.GetValue<string>() ?? "Failed",
            };
            var it = new ListViewItem(name) { Tag = j["id"]?.GetValue<string>() };
            it.SubItems.Add(j["from"]?.GetValue<string>() ?? "");
            it.SubItems.Add(text);
            _list.Items.Add(it);
            if (sel != null && (it.Tag as string) == sel) it.Selected = true;
        }
        _list.EndUpdate();
    }
}
