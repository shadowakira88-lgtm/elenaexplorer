using System.Diagnostics;
using System.Drawing;

namespace ShadowExplorer;

public sealed class MainForm : Form
{
    private readonly DavServer _dav = new();
    private readonly PcIdentity _pc = PcIdentity.LoadOrCreate();
    private PcServer _srv = null!;
    private readonly ListView _list = new();
    private readonly Label _hint = new();
    private readonly NotifyIcon _tray = new();
    private readonly System.Windows.Forms.Timer _timer = new();
    private bool _exiting;
    private bool _refreshing;

    public MainForm()
    {
        Text = "Shadow Explorer  (build " + Updater.CurrentBuild + ")";
        Icon = Icon.ExtractAssociatedIcon(Application.ExecutablePath);
        ClientSize = new Size(860, 440);
        MinimumSize = new Size(640, 360);
        StartPosition = FormStartPosition.CenterScreen;
        Theme.Apply(this);

        var title = new Label
        {
            Text = "Shadow Explorer",
            Font = Theme.Title,
            ForeColor = Theme.Text,
            AutoSize = true,
            Location = new Point(20, 16),
        };
        var sub = new Label
        {
            Text = "Paired devices. Select one and press Explore to open its files in Windows Explorer",
            ForeColor = Theme.Muted,
            AutoSize = true,
            Location = new Point(22, 54),
        };

        _list.View = View.Details;
        _list.FullRowSelect = true;
        _list.MultiSelect = false;
        _list.HideSelection = false;
        _list.Columns.Add("Device", 150);
        _list.Columns.Add("Status", 100);
        _list.Columns.Add("Storage", 360);
        _list.Columns.Add("Address", 200);
        _list.Location = new Point(20, 92);
        _list.Size = new Size(ClientSize.Width - 40, ClientSize.Height - 92 - 150);
        Theme.StyleList(_list, new[] { 2.2, 1.5, 4.2, 2.4 }, statusCol: 1);
        _list.Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right | AnchorStyles.Bottom;
        _list.DoubleClick += (_, _) => Explore();

        var bar = new FlowLayoutPanel
        {
            Location = new Point(20, ClientSize.Height - 142),
            Size = new Size(ClientSize.Width - 40, 96),
            Anchor = AnchorStyles.Left | AnchorStyles.Right | AnchorStyles.Bottom,
            WrapContents = true,
        };
        bar.Controls.Add(MakeButton("Explore", (_, _) => Explore(), true));
        bar.Controls.Add(MakeButton("Remote control", (_, _) => OpenRemote(), false));
        bar.Controls.Add(MakeButton("Add device", (_, _) => AddPhone(), false));
        bar.Controls.Add(MakeButton("Pair with...", async (_, _) => await PairWith(), false));
        bar.Controls.Add(MakeButton("Remove", (_, _) => RemovePhone(), false));
        bar.Controls.Add(MakeButton("Refresh", async (_, _) => await RefreshStatus(), false));
        bar.Controls.Add(MakeButton("My PC code (QR)", (_, _) => ShowPcCode(), false));
        bar.Controls.Add(MakeButton("Downloads", (_, _) => { using var f = new DownloadsForm(); f.ShowDialog(this); }, false));
        bar.Controls.Add(MakeButton("Settings", (_, _) => ShowSettings(), false));
        bar.Controls.Add(MakeButton("Check for update", async (_, _) => await CheckUpdate(true), false));
        bar.Controls.Add(MakeButton("Big files fix", (_, _) => BigFilesFix(), false));

        _hint.ForeColor = Theme.Muted;
        _hint.Location = new Point(22, ClientSize.Height - 40);
        _hint.Size = new Size(ClientSize.Width - 44, 34);
        _hint.Anchor = AnchorStyles.Left | AnchorStyles.Right | AnchorStyles.Bottom;
        _hint.Font = new Font("Segoe UI", 9f);

        Controls.AddRange(new Control[] { title, sub, _list, bar, _hint });
        Theme.Style(this);

        var menu = new ContextMenuStrip();
        menu.Items.Add("Open", null, (_, _) => ShowMe());
        menu.Items.Add("Exit", null, (_, _) =>
        {
            _exiting = true;
            Close();
        });
        Theme.StyleMenu(menu);
        _tray.Icon = Icon;
        _tray.Text = "Shadow Explorer";
        _tray.ContextMenuStrip = menu;
        _tray.Visible = true;
        _tray.DoubleClick += (_, _) => ShowMe();

        _timer.Interval = 8000;
        _timer.Tick += async (_, _) => await RefreshStatus();

        Load += async (_, _) =>
        {
            if (!_dav.Start())
            {
                MessageBox.Show("Could not start the local file server (ports 18742-18761 are busy).", "Shadow Explorer");
            }
            _srv = MakeServer();
            if (!_srv.Start())
                MessageBox.Show("Phones cannot reach this PC: could not listen on port " + _pc.Port + " (" + _srv.Error + ").", "Shadow Explorer");
            Fill();
            await RefreshStatus();
            _timer.Start();
            _wanTimer.Interval = 5 * 60_000;
            _wanTimer.Tick += async (_, _) => { if (_pc.WanPublish) await Wan.Publish(_pc); };
            _wanTimer.Start();
            if (_pc.WanPublish) _ = Wan.Publish(_pc);
            await CheckUpdate(false);
        };
        FormClosing += (_, e) =>
        {
            if (!_exiting && e.CloseReason == CloseReason.UserClosing)
            {
                e.Cancel = true;
                Hide();
                _tray.ShowBalloonTip(2500, "Shadow Explorer", "Still running here. Opened phone folders need it to stay on.", ToolTipIcon.Info);
                return;
            }
            _timer.Stop();
            _dav.Stop();
            _srv?.Stop();
            _tray.Visible = false;
        };
    }

    private static Button MakeButton(string text, EventHandler click, bool primary) => Theme.MakeButton(text, click, primary);

    private static string Gb(long b) => b >= 1L << 30 ? $"{b / (double)(1L << 30):0.#} GB" : $"{b / (double)(1L << 20):0} MB";

    private readonly System.Windows.Forms.Timer _wanTimer = new();

    private void ShowSettings()
    {
        using var f = new Form
        {
            Text = "Settings",
            ClientSize = new Size(480, 580),
            StartPosition = FormStartPosition.CenterParent,
            FormBorderStyle = FormBorderStyle.FixedDialog,
            MaximizeBox = false,
            MinimizeBox = false,
        };
        var l1 = new Label { Text = "PC name (shown on the phone)", AutoSize = true, Location = new Point(16, 16) };
        var name = new TextBox { Text = _pc.Name, Location = new Point(16, 40), Width = 440 };
        var l2 = new Label { Text = "Port phones use to reach this PC (1024-65535)", AutoSize = true, Location = new Point(16, 80) };
        var port = new NumericUpDown { Minimum = 1024, Maximum = 65535, Value = Math.Clamp(_pc.Port, 1024, 65535), Location = new Point(16, 104), Width = 120 };
        var ro = new CheckBox { Text = "Read only (phones can't change or delete files)", Checked = _pc.ReadOnly, AutoSize = true, Location = new Point(16, 148) };
        var wanCb = new CheckBox { Text = "Publish internet address (so phones find this PC without DDNS)", Checked = _pc.WanPublish, AutoSize = true, Location = new Point(16, 182) };
        var wanL = new Label { Text = "Port opened on the router (0 = same as above)", AutoSize = true, Location = new Point(16, 212) };
        var wanPort = new NumericUpDown { Minimum = 0, Maximum = 65535, Value = Math.Clamp(_pc.WanPort, 0, 65535), Location = new Point(16, 236), Width = 120 };
        var wanNote = new Label
        {
            Text = "Only the internet IP and port are saved online, never the pairing token. The router must forward the port and your ISP must give a real public IP (not CGNAT). " + Wan.Status,
            ForeColor = Color.FromArgb(184, 196, 214),
            Location = new Point(16, 266),
            Size = new Size(440, 56),
        };
        var note = new Label
        {
            Text = "If you change the port or the name, show the QR again (My PC code) and scan it on the phone to pair again.\nIf the phone is outside your home Wi-Fi, forward this port on the router to this PC.",
            ForeColor = Color.FromArgb(184, 196, 214),
            Location = new Point(16, 330),
            Size = new Size(440, 56),
        };
        var rcCb = new CheckBox { Text = "Allow remote control (paired phones can see and control this PC's screen)", Checked = _pc.RemoteControl, AutoSize = true, Location = new Point(16, 392) };
        var introCb = new CheckBox { Text = "Let paired devices add other devices here", Checked = _pc.AllowIntro, AutoSize = true, Location = new Point(16, 420) };
        var elevated = Admin.IsElevated;
        var adminBtn = MakeButton(elevated ? "Running as administrator" : "Restart as administrator", (_, _) =>
        {
            if (!Admin.Restart()) { MessageBox.Show("Windows did not give permission, so nothing changed.", "Shadow Explorer"); return; }
            _exiting = true;
            f.Close();
            BeginInvoke(Close);
        }, false);
        adminBtn.Location = new Point(16, 452);
        adminBtn.Width = 220;
        adminBtn.Enabled = !elevated;
        var adminNote = new Label
        {
            Text = elevated ? "Remote control can use Task Manager and other administrator windows." : "Needed to control Task Manager and other administrator windows from a remote device.",
            ForeColor = Color.FromArgb(184, 196, 214),
            Location = new Point(244, 448),
            Size = new Size(212, 52),
        };
        var adminStart = new CheckBox { Text = "Start with Windows as administrator", Checked = elevated && Admin.StartsAsAdmin(), AutoSize = true, Enabled = elevated, Location = new Point(16, 506) };
        var save = MakeButton("Save", (_, _) =>
        {
            if (elevated && adminStart.Checked != Admin.StartsAsAdmin() && !Admin.SetStartsAsAdmin(adminStart.Checked))
                MessageBox.Show("Could not change the start with Windows setting.", "Shadow Explorer");
            var n = name.Text.Trim();
            if (n.Length == 0) n = Environment.MachineName;
            var changed = n != _pc.Name || (int)port.Value != _pc.Port;
            _pc.Name = n;
            _pc.ReadOnly = ro.Checked;
            _pc.RemoteControl = rcCb.Checked;
            _pc.AllowIntro = introCb.Checked;
            _pc.WanPublish = wanCb.Checked;
            _pc.WanPort = (int)wanPort.Value;
            var newPort = (int)port.Value;
            if (newPort != _pc.Port)
            {
                var old = _pc.Port;
                _srv.Stop();
                _pc.Port = newPort;
                _srv = MakeServer();
                if (!_srv.Start())
                {
                    MessageBox.Show("Port " + newPort + " cannot be used (" + _srv.Error + "). Going back to " + old + ".", "Shadow Explorer");
                    _pc.Port = old;
                    _srv = MakeServer();
                    _srv.Start();
                }
            }
            _pc.Save();
            if (_pc.WanPublish) _ = Wan.Publish(_pc);
            f.DialogResult = DialogResult.OK;
            if (changed) MessageBox.Show("Saved. Press My PC code (QR) and scan it again on the phone.", "Shadow Explorer");
        }, true);
        save.Location = new Point(16, 538);
        var cancel = MakeButton("Cancel", (_, _) => f.Close(), false);
        cancel.Location = new Point(100, 538);
        var hid = MakeButton("Hidden from paired devices...", (_, _) => ShowHiddenShare(f), false);
        hid.Location = new Point(190, 538);
        hid.Width = 250;
        f.Controls.AddRange(new Control[] { l1, name, l2, port, ro, wanCb, wanL, wanPort, wanNote, note, rcCb, introCb, adminBtn, adminNote, adminStart, save, cancel, hid });
        Theme.Apply(f);
        f.ShowDialog(this);
    }

    private void ShowHiddenShare(Form owner)
    {
        var d = new Form { Text = "Hidden from paired devices", Width = 480, Height = 360, StartPosition = FormStartPosition.CenterParent, FormBorderStyle = FormBorderStyle.FixedDialog, MaximizeBox = false, MinimizeBox = false };
        var info = new Label { Text = "Drives and folders of this PC that paired devices cannot see. This PC still shows them.", Location = new Point(16, 12), Size = new Size(440, 36) };
        var list = new ListBox { Location = new Point(16, 52), Size = new Size(440, 220) };
        foreach (var h in _pc.HiddenShare) list.Items.Add(h);
        var show = MakeButton("Show again", (_, _) =>
        {
            if (list.SelectedItem is not string s) return;
            lock (_pc) { _pc.HiddenShare.Remove(s); _pc.Save(); }
            list.Items.Remove(s);
        }, true);
        show.Location = new Point(16, 282);
        d.Controls.AddRange(new Control[] { info, list, show });
        Theme.Apply(d);
        d.ShowDialog(owner);
    }

    private bool _updating;

    private PcServer MakeServer() => new PcServer(_pc)
    {
        PeersChanged = () => BeginInvoke(() => { Fill(); }),
        ConfirmInstall = (file, app) =>
        {
            var tcs = new TaskCompletionSource<bool>();
            BeginInvoke(() =>
            {
                var r = MessageBox.Show(
                    "A paired device wants to install or update:\n\n" + file +
                    "\n\nThe file was saved in Downloads\\ElenaApps. Run it now?",
                    "Shadow Explorer", MessageBoxButtons.YesNo, MessageBoxIcon.Question, MessageBoxDefaultButton.Button2);
                tcs.TrySetResult(r == DialogResult.Yes);
            });
            return tcs.Task;
        },
        ExitRequested = () => BeginInvoke(() =>
        {
            _exiting = true;
            Close();
        }),
    };

    private async Task CheckUpdate(bool manual)
    {
        if (_updating) return;
        _updating = true;
        try
        {
            var f = await Updater.Check();
            if (f == null)
            {
                if (manual) MessageBox.Show("You already have the newest version (build " + Updater.CurrentBuild + ").", "Shadow Explorer");
                return;
            }
            var ask = MessageBox.Show(
                "A new version is available (build " + f.Build + ", you have " + Updater.CurrentBuild + ").\nUpdate now? The app restarts.",
                "Shadow Explorer", MessageBoxButtons.YesNo, MessageBoxIcon.Question);
            if (ask != DialogResult.Yes) return;
            var say = new Progress<string>(t => _hint.Text = t);
            await Updater.Install(f, say);
            _exiting = true;
            Close();
        }
        catch (Exception e)
        {
            if (manual) MessageBox.Show("Could not update: " + e.Message, "Shadow Explorer");
        }
        finally
        {
            _updating = false;
        }
    }

    private void ShowPcCode()
    {
        var code = _pc.MakeCode();
        var png = new QRCoder.PngByteQRCode(new QRCoder.QRCodeGenerator().CreateQrCode(code, QRCoder.QRCodeGenerator.ECCLevel.L)).GetGraphic(8);
        using var f = new Form
        {
            Text = "My PC code",
            ClientSize = new Size(500, 640),
            StartPosition = FormStartPosition.CenterParent,
            FormBorderStyle = FormBorderStyle.FixedDialog,
            MaximizeBox = false,
            MinimizeBox = false,
        };
        var pic = new PictureBox
        {
            Image = Image.FromStream(new MemoryStream(png)),
            SizeMode = PictureBoxSizeMode.Zoom,
            BackColor = Color.White,
            Location = new Point(40, 16),
            Size = new Size(420, 420),
        };
        var addrs = string.Join("   ", PcIdentity.LanAddresses().Select(a => a + ":" + _pc.Port));
        var info = new Label
        {
            Text = "On the phone: Shadow Explorer > Add device > Scan QR.\nPC name: " + _pc.Name + "\nAddress: " + (addrs.Length == 0 ? "no network found" : addrs) +
                   "\nPhone and PC must be on the same Wi-Fi/LAN. If Windows asks about the firewall, press Allow.\nAnyone with this code can open the files on this PC - keep it private.",
            ForeColor = Color.FromArgb(184, 196, 214),
            Location = new Point(20, 446),
            Size = new Size(460, 110),
        };
        var ro = new CheckBox { Text = "Read only (phones can't change or delete files)", Checked = _pc.ReadOnly, AutoSize = true, Location = new Point(20, 562) };
        ro.CheckedChanged += (_, _) => { _pc.ReadOnly = ro.Checked; _pc.Save(); };
        var copy = MakeButton("Copy code", (_, _) => { Clipboard.SetText(code); }, true);
        copy.Location = new Point(20, 596);
        var close = MakeButton("Close", (_, _) => f.Close(), false);
        close.Location = new Point(140, 596);
        f.Controls.AddRange(new Control[] { pic, info, ro, copy, close });
        Theme.Apply(f);
        f.ShowDialog(this);
    }

    private void ShowMe()
    {
        Show();
        WindowState = FormWindowState.Normal;
        Activate();
    }

    private Peer? Selected()
    {
        if (_list.SelectedItems.Count == 0) return null;
        return _list.SelectedItems[0].Tag as Peer;
    }

    private void Fill()
    {
        var keep = Selected()?.Id;
        _list.BeginUpdate();
        _list.Items.Clear();
        foreach (var p in PeerStore.Load())
        {
            var it = new ListViewItem(p.Name) { Tag = p };
            it.SubItems.Add("checking...");
            it.SubItems.Add("");
            it.SubItems.Add(p.Addrs.FirstOrDefault() ?? "");
            _list.Items.Add(it);
            if (p.Id == keep) it.Selected = true;
        }
        _list.EndUpdate();
        _hint.Text = _list.Items.Count == 0
            ? "No device yet. On the other device open Shadow Explorer > My pairing code > Copy code, then press Add device here"
            : "";
    }

    private async Task RefreshStatus()
    {
        if (_refreshing) return;
        _refreshing = true;
        try
        {
            var items = _list.Items.Cast<ListViewItem>().ToList();
            foreach (var it in items)
            {
                if (it.Tag is not Peer p) continue;
                try
                {
                    var c = _dav.ClientFor(p);
                    using var cts = new CancellationTokenSource(TimeSpan.FromSeconds(8));
                    var info = await c.Info(true, cts.Token);
                    it.SubItems[1].Text = "Online";
                    it.SubItems[2].Text = string.Join("   |   ", info.Roots.Select(r => r.Total > 0
                        ? $"{r.Label}: {Gb(r.Free)} free of {Gb(r.Total)}" : r.Label));
                    it.SubItems[3].Text = c.BaseAddress ?? "";
                    if (info.Name != p.Name && info.Name.Length > 0)
                    {
                        p.Name = info.Name;
                        PeerStore.Upsert(p);
                        it.Text = info.Name;
                    }
                }
                catch (Exception e)
                {
                    it.SubItems[1].Text = "Not reachable";
                    _hint.Text = e is OperationCanceledException or TaskCanceledException or TimeoutException
                        ? $"{p.Name}: no answer. Check that it is on, sharing is ON and it is on the same network"
                        : $"{p.Name}: {e.Message}";
                    it.SubItems[3].Text = e is PhoneException ? e.Message : p.Addrs.FirstOrDefault() ?? "";
                }
            }
        }
        finally
        {
            _refreshing = false;
        }
    }

    private void OpenRemote()
    {
        var p = Selected();
        if (p == null)
        {
            MessageBox.Show("Select a device first.", "Shadow Explorer");
            return;
        }
        var f = new RemoteForm(_dav.ClientFor(p), p.Name);
        f.Show(this);
    }

    private void Explore()
    {
        var p = Selected();
        if (p == null)
        {
            MessageBox.Show("Select a phone first.", "Shadow Explorer");
            return;
        }
        if (_dav.Port == 0)
        {
            MessageBox.Show("The local file server is not running.", "Shadow Explorer");
            return;
        }
        var name = DavServer.DeviceName(p, PeerStore.Load());
        var unc = $@"\\localhost@{_dav.Port}\DavWWWRoot\{name}";
        try
        {
            Process.Start(new ProcessStartInfo("explorer.exe", "\"" + unc + "\"") { UseShellExecute = true });
            _hint.Text = "Opening " + unc + "  (if Windows says it cannot find the path, start the 'WebClient' service in Windows Services).";
        }
        catch (Exception e)
        {
            MessageBox.Show("Could not open Windows Explorer: " + e.Message, "Shadow Explorer");
        }
    }

    private async void AddPhone()
    {
        using var dlg = new Form
        {
            Text = "Add device",
            ClientSize = new Size(520, 250),
            StartPosition = FormStartPosition.CenterParent,
            FormBorderStyle = FormBorderStyle.FixedDialog,
            MaximizeBox = false,
            MinimizeBox = false,
        };
        var lab = new Label
        {
            Text = "On the phone: Shadow Explorer > My pairing code > Copy code. Send it to this PC and paste it here.\nIt starts with ELX1-",
            Location = new Point(14, 12),
            Size = new Size(492, 44),
        };
        var box = new TextBox { Multiline = true, Location = new Point(14, 62), Size = new Size(492, 120), ScrollBars = ScrollBars.Vertical };
        var ok = MakeButton("Pair", (_, _) => dlg.DialogResult = DialogResult.OK, true);
        ok.Location = new Point(14, 198);
        var cancel = MakeButton("Cancel", (_, _) => dlg.DialogResult = DialogResult.Cancel, false);
        cancel.Location = new Point(90, 198);
        dlg.Controls.AddRange(new Control[] { lab, box, ok, cancel });
        try
        {
            if (Clipboard.ContainsText() && Clipboard.GetText().Contains("ELX1-")) box.Text = Clipboard.GetText();
        }
        catch
        {
        }
        Theme.Apply(dlg);
        if (dlg.ShowDialog(this) != DialogResult.OK) return;

        var p = PeerStore.ParseCode(box.Text);
        if (p == null)
        {
            MessageBox.Show("That code is not valid.", "Shadow Explorer");
            return;
        }
        try
        {
            Cursor = Cursors.WaitCursor;
            var c = new PhoneClient(p);
            using var cts = new CancellationTokenSource(TimeSpan.FromSeconds(15));
            var info = await c.Info(true, cts.Token);
            var addrs = new List<string>();
            if (c.BaseAddress != null) addrs.Add(c.BaseAddress);
            addrs.AddRange(info.Addrs);
            addrs.AddRange(p.Addrs);
            p.Addrs = addrs.Distinct().Take(8).ToList();
            if (info.Name.Length > 0) p.Name = info.Name;
            PeerStore.Upsert(p);
            Fill();
            await RefreshStatus();
            MessageBox.Show("Paired with " + p.Name + ". Select it and press Explore.", "Shadow Explorer");
        }
        catch (Exception e)
        {
            MessageBox.Show("Could not connect: " + e.Message + "\n\nCheck that sharing is ON on the phone and both are on the same Wi-Fi.", "Shadow Explorer");
        }
        finally
        {
            Cursor = Cursors.Default;
        }
    }

    /// <summary>Makes the selected device and another paired device list each other.</summary>
    private async Task PairWith()
    {
        var a = Selected();
        if (a == null) return;
        var others = PeerStore.Load().Where(x => x.Id != a.Id).ToList();
        if (others.Count == 0)
        {
            MessageBox.Show("Pair at least two devices first.", "Shadow Explorer");
            return;
        }
        using var f = new Form
        {
            Text = "Pair " + a.Name + " with", StartPosition = FormStartPosition.CenterParent, ClientSize = new Size(420, 320),
            FormBorderStyle = FormBorderStyle.FixedDialog, MaximizeBox = false, MinimizeBox = false,
        };
        var hint = new Label { Text = "Both devices will list each other and can open each other's files. Both must be online.", Location = new Point(12, 10), Size = new Size(396, 40) };
        var lb = new ListBox { Location = new Point(12, 56), Size = new Size(396, 200), DisplayMember = "Name" };
        foreach (var o in others) lb.Items.Add(o);
        lb.SelectedIndex = 0;
        var ok = new Button { Text = "Pair", DialogResult = DialogResult.OK, Location = new Point(12, 270), Width = 100 };
        var cancel = new Button { Text = "Cancel", DialogResult = DialogResult.Cancel, Location = new Point(120, 270), Width = 100 };
        f.Controls.AddRange(new Control[] { hint, lb, ok, cancel });
        f.AcceptButton = ok;
        f.CancelButton = cancel;
        Theme.Apply(f);
        if (f.ShowDialog(this) != DialogResult.OK || lb.SelectedItem is not Peer b) return;
        Cursor = Cursors.WaitCursor;
        try
        {
            var ca = new PhoneClient(a);
            var cb = new PhoneClient(b);
            var e1 = await ca.Introduce(b, _pc.Id, CancellationToken.None);
            var e2 = await cb.Introduce(a, _pc.Id, CancellationToken.None);
            var msg = e1 == null && e2 == null ? a.Name + " and " + b.Name + " now list each other." : string.Join("\n", new[] { e1, e2 }.Where(x => x != null));
            MessageBox.Show(msg, "Shadow Explorer");
        }
        finally
        {
            Cursor = Cursors.Default;
        }
    }

    private void RemovePhone()
    {
        var p = Selected();
        if (p == null) return;
        if (MessageBox.Show("Remove " + p.Name + "?", "Shadow Explorer", MessageBoxButtons.YesNo) != DialogResult.Yes) return;
        PeerStore.Remove(p.Id);
        Fill();
    }

    private void BigFilesFix()
    {
        var ask = MessageBox.Show(
            "Windows only lets network folders copy files up to 50 MB by default. This sets the limit to 4 GB and restarts the WebClient service.\n" +
            "Windows will ask for administrator permission. Continue?",
            "Big files fix", MessageBoxButtons.YesNo);
        if (ask != DialogResult.Yes) return;
        try
        {
            var psi = new ProcessStartInfo("cmd.exe",
                "/c reg add HKLM\\SYSTEM\\CurrentControlSet\\Services\\WebClient\\Parameters /v FileSizeLimitInBytes /t REG_DWORD /d 4294967295 /f && net stop webclient & net start webclient")
            {
                Verb = "runas",
                UseShellExecute = true,
                WindowStyle = ProcessWindowStyle.Hidden,
            };
            Process.Start(psi);
        }
        catch (Exception e)
        {
            MessageBox.Show("Not done: " + e.Message, "Big files fix");
        }
    }
}
