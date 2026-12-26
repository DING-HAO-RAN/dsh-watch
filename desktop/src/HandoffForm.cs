using System;
using System.Collections;
using System.Collections.Generic;
using System.Drawing;
using System.Net;
using System.Text;
using System.Threading;
using System.Windows.Forms;

namespace DshRelay
{
    /// <summary>交接助手的轻量桌面窗口：只显示账号与已确认手表，不再提供旧中继控制台。</summary>
    public class HandoffForm : Form
    {
        private readonly RemoteHandoffHost host;
        private readonly bool startHidden;
        private readonly bool suppressPrompt;
        private NotifyIcon tray;
        private bool reallyClosing;
        private Label accountLabel;
        private Label watchLabel;
        private Label noteLabel;
        private System.Windows.Forms.Timer timer;
        private readonly HashSet<string> prompted = new HashSet<string>();

        public HandoffForm(RemoteHandoffHost host, bool background, bool suppressPrompt)
        {
            this.host = host;
            startHidden = background;
            this.suppressPrompt = suppressPrompt;
            Text = "DSH Remote 账号交接助手";
            StartPosition = FormStartPosition.CenterScreen;
            ClientSize = new Size(560, 400);
            MinimumSize = new Size(480, 340);
            BackColor = Color.FromArgb(24, 24, 27);
            ForeColor = Color.FromArgb(236, 236, 240);
            Font = new Font("Microsoft YaHei UI", 9.5f);
            AutoScaleMode = AutoScaleMode.Dpi;

            var root = new TableLayoutPanel();
            root.Dock = DockStyle.Fill;
            root.Padding = new Padding(22);
            root.ColumnCount = 1;
            root.RowCount = 6;
            root.BackColor = BackColor;
            root.RowStyles.Add(new RowStyle(SizeType.AutoSize));
            root.RowStyles.Add(new RowStyle(SizeType.Percent, 50f));
            root.RowStyles.Add(new RowStyle(SizeType.AutoSize));
            root.RowStyles.Add(new RowStyle(SizeType.Percent, 35f));
            root.RowStyles.Add(new RowStyle(SizeType.AutoSize));
            root.RowStyles.Add(new RowStyle(SizeType.AutoSize));
            Controls.Add(root);

            var heading = new Label();
            heading.Text = "DSH Remote 账号交接助手";
            heading.Font = new Font("Microsoft YaHei UI", 14f, FontStyle.Bold);
            heading.ForeColor = Color.FromArgb(245, 190, 90);
            heading.AutoSize = true;
            heading.Margin = new Padding(0, 0, 0, 10);
            root.Controls.Add(heading, 0, 0);

            root.Controls.Add(Section("本机 remote 插件账号", out accountLabel), 0, 1);

            var watchTitle = new Label();
            watchTitle.Text = "已确认的手表（之后自动同步）";
            watchTitle.Font = new Font("Microsoft YaHei UI", 10f, FontStyle.Bold);
            watchTitle.ForeColor = Color.FromArgb(245, 190, 90);
            watchTitle.AutoSize = true;
            watchTitle.Margin = new Padding(0, 12, 0, 6);
            root.Controls.Add(watchTitle, 0, 2);

            root.Controls.Add(Section("已确认设备列表", out watchLabel), 0, 3);

            noteLabel = new Label();
            noteLabel.AutoSize = true;
            noteLabel.ForeColor = Color.FromArgb(160, 163, 174);
            noteLabel.Text = "旧中继服务已停用；仅在局域网内交接账号。";
            noteLabel.Margin = new Padding(0, 8, 0, 8);
            root.Controls.Add(noteLabel, 0, 4);

            var actions = new FlowLayoutPanel();
            actions.FlowDirection = FlowDirection.RightToLeft;
            actions.Dock = DockStyle.Fill;
            actions.AutoSize = true;
            actions.Margin = new Padding(0);
            var quit = MakeButton("退出", false);
            quit.Click += delegate
            {
                reallyClosing = true;
                Close();
            };
            actions.Controls.Add(quit);
            var refresh = MakeButton("刷新", true);
            refresh.Click += delegate { RefreshState(); };
            actions.Controls.Add(refresh);
            root.Controls.Add(actions, 0, 5);

            BuildTray();
            host.PendingRequested += OnPendingRequested;
            timer = new System.Windows.Forms.Timer();
            timer.Interval = 1500;
            timer.Tick += delegate { RefreshState(); };
            timer.Start();
            RefreshState();
        }

        private Panel Section(string title, out Label body)
        {
            var panel = new Panel();
            panel.Dock = DockStyle.Fill;
            panel.BackColor = Color.FromArgb(38, 38, 44);
            panel.Padding = new Padding(12);
            panel.Margin = new Padding(0, 0, 0, 8);
            body = new Label();
            body.Dock = DockStyle.Fill;
            body.AutoEllipsis = true;
            body.ForeColor = Color.FromArgb(225, 227, 234);
            body.Font = new Font("Microsoft YaHei UI", 9.2f);
            body.Padding = new Padding(0, title.Length > 0 ? 22 : 4, 0, 0);
            if (title.Length > 0)
            {
                var caption = new Label();
                caption.Text = title;
                caption.Dock = DockStyle.Top;
                caption.Height = 22;
                caption.ForeColor = Color.FromArgb(245, 190, 90);
                caption.Font = new Font("Microsoft YaHei UI", 9.6f, FontStyle.Bold);
                panel.Controls.Add(caption);
            }
            panel.Controls.Add(body);
            return panel;
        }

        private Button MakeButton(string text, bool primary)
        {
            var button = new Button();
            button.Text = text;
            button.Width = 96;
            button.Height = 34;
            button.FlatStyle = FlatStyle.Flat;
            button.FlatAppearance.BorderSize = 0;
            button.BackColor = primary ? Color.FromArgb(245, 190, 90) : Color.FromArgb(52, 54, 62);
            button.ForeColor = primary ? Color.FromArgb(28, 22, 10) : Color.FromArgb(235, 236, 240);
            button.Margin = new Padding(8, 0, 0, 0);
            return button;
        }

        private void BuildTray()
        {
            tray = new NotifyIcon();
            tray.Text = "DSH Remote 交接助手";
            tray.Icon = MakeIcon();
            var menu = new ContextMenuStrip();
            menu.Items.Add("打开窗口", null, delegate { RestoreWindow(); });
            menu.Items.Add(new ToolStripSeparator());
            menu.Items.Add("退出", null, delegate { reallyClosing = true; Close(); });
            tray.ContextMenuStrip = menu;
            tray.MouseClick += delegate (object sender, MouseEventArgs e) { if (e.Button == MouseButtons.Left) RestoreWindow(); };
            tray.DoubleClick += delegate { RestoreWindow(); };
            tray.Visible = true;
        }

        private static Icon MakeIcon()
        {
            try
            {
                using (var bitmap = new Bitmap(32, 32))
                {
                    using (Graphics g = Graphics.FromImage(bitmap))
                    {
                        g.SmoothingMode = System.Drawing.Drawing2D.SmoothingMode.AntiAlias;
                        g.Clear(Color.Transparent);
                        using (var pen = new Pen(Color.FromArgb(245, 190, 90), 3.2f))
                        {
                            g.DrawEllipse(pen, 4f, 4f, 24f, 24f);
                            g.DrawLine(pen, 16f, 16f, 16f, 9f);
                            g.DrawLine(pen, 16f, 16f, 21.5f, 19f);
                        }
                    }
                    IntPtr handle = bitmap.GetHicon();
                    try { using (Icon borrowed = Icon.FromHandle(handle)) return (Icon)borrowed.Clone(); }
                    finally { NativeMethods.DestroyIcon(handle); }
                }
            }
            catch { return SystemIcons.Application; }
        }

        private void RestoreWindow()
        {
            if (WindowState == FormWindowState.Minimized) WindowState = FormWindowState.Normal;
            Show();
            Activate();
        }

        protected override void OnShown(EventArgs e)
        {
            base.OnShown(e);
            if (startHidden) Hide();
        }

        protected override void OnFormClosing(FormClosingEventArgs e)
        {
            if (!reallyClosing && e.CloseReason == CloseReason.UserClosing)
            {
                e.Cancel = true;
                Hide();
                return;
            }
            timer.Stop();
            if (tray != null)
            {
                tray.Visible = false;
                tray.Dispose();
                tray = null;
            }
            base.OnFormClosing(e);
        }

        private void RefreshState()
        {
            try
            {
                Dictionary<string, object> state = host.BuildLocalState();
                StringBuilder accounts = new StringBuilder();
                var list = state.ContainsKey("accounts") ? state["accounts"] as IList : null;
                if (list == null || list.Count == 0)
                {
                    accounts.Append("未找到已登录的 ds-harness-remote 插件账号。\n请在 DSH 的 Remote 插件里登录，并确认插件已启用。");
                }
                else
                {
                    foreach (object item in list)
                    {
                        var map = item as Dictionary<string, object>;
                        if (map == null) continue;
                        accounts.Append(RemoteHandoffHost.Text(map, "account"));
                        accounts.Append("  ·  ");
                        accounts.Append(RemoteHandoffHost.Text(map, "hostName"));
                        accounts.Append("\n服务器：");
                        accounts.Append(RemoteHandoffHost.Text(map, "serverUrl"));
                        accounts.Append("  ·  ");
                        bool fresh = map.ContainsKey("hasFreshToken") && map["hasFreshToken"] is bool && (bool)map["hasFreshToken"];
                        accounts.Append(fresh ? "令牌可用" : "等待插件刷新令牌");
                        accounts.Append("\n");
                    }
                }
                accountLabel.Text = accounts.ToString().TrimEnd('\n');
                var watches = state.ContainsKey("trusted") ? state["trusted"] as IList : null;
                if (watches == null || watches.Count == 0)
                {
                    watchLabel.Text = "还没有手表完成首次确认。\n手表请求时会在这里弹出确认框。";
                }
                else
                {
                    var text = new StringBuilder();
                    foreach (object item in watches)
                    {
                        var map = item as Dictionary<string, object>;
                        if (map == null) continue;
                        text.Append("✓ ");
                        text.Append(RemoteHandoffText(map, "name"));
                        text.Append("  ·  客户端 ");
                        text.Append(RemoteHandoffText(map, "clientDeviceId"));
                        text.Append("\n");
                    }
                    watchLabel.Text = text.ToString().TrimEnd('\n');
                }
                noteLabel.Text = "局域网端口 " + host.Port.ToString() + "  ·  开机自启已开启  ·  旧中继服务未启动";
            }
            catch { }
        }

        private static string RemoteHandoffText(Dictionary<string, object> map, string key)
        {
            return RemoteHandoffHost.Text(map, key);
        }

        private void OnPendingRequested(RemoteHandoffHost.BindRequest request)
        {
            if (suppressPrompt) return;
            if (IsDisposed) return;
            try
            {
                var timer = new System.Threading.Timer(delegate
                {
                    try
                    {
                        if (!IsDisposed) BeginInvoke(new Action(delegate { OfferBinding(request); }));
                    }
                    catch { }
                }, null, 450, Timeout.Infinite);
            }
            catch { }
        }

        private void OfferBinding(RemoteHandoffHost.BindRequest request)
        {
            if (IsDisposed || prompted.Contains(request.Id)) return;
            prompted.Add(request.Id);
            Dictionary<string, object> state = host.BuildLocalState();
            bool pending = false;
            var requests = state.ContainsKey("requests") ? state["requests"] as IList : null;
            if (requests != null)
            {
                foreach (object item in requests)
                {
                    var map = item as Dictionary<string, object>;
                    if (map != null && RemoteHandoffHost.Text(map, "id") == request.Id
                        && RemoteHandoffHost.Text(map, "status") == "pending") { pending = true; break; }
                }
            }
            if (!pending) return;
            string who = (request.Name ?? "DSH 手表") + (string.IsNullOrEmpty(request.Model) ? "" : "（" + request.Model + "）");
            string message = "手表：" + who + "\n来源：" + (request.Address ?? "") + "\n\n"
                + "允许它导入本机已登录的 remote 插件账号吗？\n"
                + "同意后，这台手表会记住为已确认设备，以后自动同步账号信息；其他设备仍需要确认。";
            DialogResult answer = MessageBox.Show(this, message, "手表请求导入 remote 账号",
                MessageBoxButtons.YesNo, MessageBoxIcon.Question, MessageBoxDefaultButton.Button2);
            if (answer == DialogResult.Yes)
            {
                ThreadPool.QueueUserWorkItem(delegate { host.ApproveNow(request.Id); });
            }
            else
            {
                host.Deny(request.Id);
            }
        }
    }

    internal static class NativeMethods
    {
        [System.Runtime.InteropServices.DllImport("user32.dll", CharSet = System.Runtime.InteropServices.CharSet.Auto)]
        internal static extern bool DestroyIcon(IntPtr handle);
    }
}
