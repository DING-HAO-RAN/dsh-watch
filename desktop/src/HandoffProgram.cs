using System;
using System.Windows.Forms;

namespace DshRelay
{
    /// <summary>
    /// 交接助手入口：只驻留托盘并响应局域网 remote 账号交接，不启动旧中继服务。
    /// 旧 MainForm / WebView2 面板源码保留作历史实现，但不参与构建。
    /// </summary>
    internal static class Program
    {
        [STAThread]
        private static void Main(string[] args)
        {
            StartupLog.StartNew();
            StartupLog.Write("DSH Remote 账号交接助手启动");
            AppDomain.CurrentDomain.UnhandledException += delegate (object sender, UnhandledExceptionEventArgs e)
            {
                StartupLog.Write("未捕获异常（程序即将退出）：");
                StartupLog.Error(e.ExceptionObject as Exception);
            };
            Application.ThreadException += delegate (object sender, System.Threading.ThreadExceptionEventArgs e)
            {
                StartupLog.Error(e.Exception);
            };

            Application.EnableVisualStyles();
            Application.SetCompatibleTextRenderingDefault(false);

            RemoteHandoffHost handoff = null;
            try
            {
                try
                {
                    bool changed = Autostart.SetEnabled(true, Application.ExecutablePath);
                    StartupLog.Write(changed ? "已设置开机自启" : "开机自启已指向当前程序");
                }
                catch (Exception error)
                {
                    StartupLog.Write("设置开机自启失败：" + error.Message);
                }
                handoff = new RemoteHandoffHost(AppDomain.CurrentDomain.BaseDirectory, StartupLog.Write);
                handoff.Start();
                bool noPrompt = false;
                if (args != null) foreach (string arg in args)
                    if (string.Equals(arg, "--no-prompt", StringComparison.OrdinalIgnoreCase)) noPrompt = true;
                Application.Run(new HandoffForm(handoff, Autostart.LaunchedInBackground(args), noPrompt));
                StartupLog.Write("交接助手退出。");
            }
            catch (Exception error)
            {
                StartupLog.Error(error);
                MessageBox.Show("DSH Remote 交接助手启动失败：\n" + error.Message
                    + "\n\n若已有交接助手在运行，请先退出旧实例。\n详细信息见程序目录下的 startup.log", "DSH Remote 交接助手",
                    MessageBoxButtons.OK, MessageBoxIcon.Error);
            }
            finally
            {
                if (handoff != null) handoff.Stop();
            }
        }
    }
}
