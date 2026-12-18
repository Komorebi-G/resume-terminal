// SPDX-License-Identifier: GPL-3.0-or-later
using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.IO.Compression;
using System.Linq;
using System.Reflection;
using System.Text;
using System.Threading;
using System.Threading.Tasks;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Markup;
using System.Windows.Media;
using System.Windows.Media.Imaging;

[assembly: AssemblyTitle("续端 PC 安装程序")]
[assembly: AssemblyProduct("Resume Terminal")]
[assembly: AssemblyVersion("0.4.0.0")]
[assembly: AssemblyFileVersion("0.4.0.0")]

internal sealed class Setup
{
    readonly Window window;
    readonly ComboBox distro;
    readonly Button primary, cancel;
    readonly CheckBox local;
    readonly string report;
    readonly string verifyDistro;
    readonly string destination = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
        "ResumeTerminal", "Desktop", "ResumeTerminal.exe");
    static readonly string Wsl = Path.Combine(Environment.SystemDirectory, "wsl.exe");
    bool busy, done;
    int exitCode;
    T Control<T>(string name) where T : class { return (T)window.FindName(name); }

    static Stream Asset(string name)
    {
        var file = Assembly.GetExecutingAssembly().GetManifestResourceStream(name);
        if (file == null) throw new InvalidDataException("安装包不完整，请重新下载。");
        return file;
    }

    static string RunWsl(string arguments)
    {
        var start = new ProcessStartInfo(Wsl, arguments) {
            UseShellExecute = false, CreateNoWindow = true, RedirectStandardInput = true, RedirectStandardOutput = true,
            RedirectStandardError = true, WorkingDirectory = Environment.GetFolderPath(Environment.SpecialFolder.UserProfile)
        };
        using (var process = Process.Start(start)) {
            process.StandardInput.Close();
            var output = Read(process.StandardOutput.BaseStream);
            var errors = Read(process.StandardError.BaseStream);
            if (arguments == "--list --quiet" && !process.WaitForExit(15000)) {
                process.Kill();
                throw new TimeoutException("WSL 未及时响应，请打开所选发行版后重试。");
            }
            process.WaitForExit();
            if (process.ExitCode != 0)
                throw new InvalidOperationException((output.Result + "\n" + errors.Result).Trim());
            return output.Result.Trim();
        }
    }

    static async Task<string> Read(Stream stream)
    {
        using (var data = new MemoryStream()) {
            await stream.CopyToAsync(data).ConfigureAwait(false);
            var bytes = data.ToArray();
            return (bytes.Contains((byte)0) ? Encoding.Unicode : Encoding.UTF8).GetString(bytes).TrimStart('\uFEFF');
        }
    }

    static string[] Distributions()
    {
        if (!File.Exists(Wsl)) return new string[0];
        return RunWsl("--list --quiet").Split(new[] {'\r','\n'}, StringSplitOptions.RemoveEmptyEntries)
            .Select(s => s.Trim()).Where(s => s.Length > 0 && !s.StartsWith("-") &&
                !s.StartsWith("docker-desktop", StringComparison.OrdinalIgnoreCase) &&
                !s.Contains("\"") && !s.Contains("\\") && !s.Any(Char.IsControl)).ToArray();
    }

    Setup(string[] args)
    {
        if (args.Length == 3 && (args[0] == "--verify" || args[0] == "--verify-ssh")) {
            verifyDistro = args[1];
            report = Path.GetFullPath(args[2]);
            Directory.CreateDirectory(report);
        }
        using (var source = Asset("Setup.xaml")) window = (Window)XamlReader.Load(source);
        using (var image = Asset("icon.ico")) {
            var decoder = new IconBitmapDecoder(image, BitmapCreateOptions.PreservePixelFormat, BitmapCacheOption.OnLoad);
            window.Icon = Control<Image>("Brand").Source = decoder.Frames.OrderByDescending(f => f.Width).First();
        }
        distro = Control<ComboBox>("Distro");
        primary = Control<Button>("Primary");
        cancel = Control<Button>("Cancel");
        local = Control<CheckBox>("PrepareLocal");
        Control<TextBlock>("Version").Text = "Resume Terminal   ·   0.4.0   ·   Windows x64";
        if (report != null) {
            local.IsChecked = args[0] == "--verify";
            window.WindowStartupLocation = WindowStartupLocation.Manual;
            window.Left = -20000; window.Top = -20000;
            window.ShowActivated = false; window.ShowInTaskbar = false;
        }
        window.MaxHeight = SystemParameters.WorkArea.Height - 24;
        window.Loaded += async (s,e) => await Load();
        window.Closing += (s,e) => { e.Cancel = busy; };
        cancel.Click += (s,e) => window.Close();
        primary.Click += async (s,e) => {
            if (done) {
                try {
                    Process.Start(new ProcessStartInfo(destination) { WorkingDirectory = Path.GetDirectoryName(destination) });
                    window.Close();
                } catch (Exception error) { Status("请从桌面打开“续端 PC”。", error.Message); }
            } else if (distro.SelectedItem == null) await Load();
            else await Install();
        };
    }

    void Status(string text, string error = null)
    {
        var status = Control<TextBlock>("Status");
        status.Text = text;
        status.Foreground = new SolidColorBrush(error == null ? Color.FromRgb(72,92,100) : Color.FromRgb(168,46,35));
        Control<Expander>("Details").Visibility = String.IsNullOrEmpty(error) ? Visibility.Collapsed : Visibility.Visible;
        Control<TextBox>("DetailText").Text = error ?? "";
    }

    void Freeze(bool value)
    {
        busy = value;
        primary.IsEnabled = cancel.IsEnabled = distro.IsEnabled = local.IsEnabled = !value;
        var progress = Control<ProgressBar>("Progress");
        progress.IsIndeterminate = value;
        progress.Visibility = value ? Visibility.Visible : Visibility.Collapsed;
    }

    async Task Load()
    {
        Freeze(true);
        Status("正在查找本机的 WSL 发行版…");
        string error = "";
        try {
            distro.ItemsSource = await Task.Run(() => Distributions());
            if (distro.Items.Count > 0) {
                if (report == null) distro.SelectedIndex = 0;
                else distro.SelectedItem = verifyDistro;
            }
        } catch (Exception ex) { error = ex.Message; }
        Freeze(false);
        if (distro.SelectedItem == null) {
            primary.Content = "重新检查";
            Status("请先从开始菜单打开 Ubuntu，按提示创建 Linux 用户。还没有 WSL 时，请用管理员 PowerShell 运行 wsl --install -d Ubuntu，按系统提示重启。", error);
            if (report != null) FinishTest("WSL not available. " + error);
            return;
        }
        bool upgrade = File.Exists(destination) && report == null;
        primary.Content = upgrade ? "更新" : "安装";
        Status(upgrade ? "请先关闭旧窗口。更新会保留主机、设置和持久终端。" : "远端主机的配套程序将在你连接并确认后单独安装。");
        if (report != null) {
            await Snapshot("installer");
            await Install();
        }
    }

    static string Deploy(string name, bool prepare, bool verify)
    {
        var dir = Path.Combine(Path.GetTempPath(), "Resume Terminal " + Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(dir);
        try {
            using (var zip = new ZipArchive(Asset("payload.zip"), ZipArchiveMode.Read)) {
                foreach (var item in zip.Entries) {
                    var target = Path.GetFullPath(Path.Combine(dir, item.FullName));
                    if (!target.StartsWith(dir + Path.DirectorySeparatorChar, StringComparison.OrdinalIgnoreCase))
                        throw new InvalidDataException("安装文件路径无效。");
                    Directory.CreateDirectory(Path.GetDirectoryName(target));
                    item.ExtractToFile(target);
                }
            }
            // WSL parses the option prefix before normal argv unquoting.
            var option = name.Any(Char.IsWhiteSpace) ? "\"" + name + "\"" : name;
            var output = RunWsl("--distribution " + option + " --cd \"" + dir +
                "\" --exec /bin/sh desktop/setup/bootstrap.sh --distro \"" + name + "\"" +
                (prepare ? "" : " --skip-local") + (verify ? " --check-bundle" : ""));
            if (verify) {
                var root = Path.Combine(dir, "installer-check");
                foreach (var file in new[] { @"Desktop\续端 PC.lnk", @"Programs\续端 PC.lnk",
                    @"Local\ResumeTerminal\Desktop\ResumeTerminal.exe", @"Local\ResumeTerminal\Desktop\settings.json" })
                    if (!File.Exists(Path.Combine(root, file))) throw new IOException("Missing " + file);
            }
            return output;
        } finally {
            try { Directory.Delete(dir, true); } catch (IOException) {} catch (UnauthorizedAccessException) {}
        }
    }

    async Task Install()
    {
        var name = (string)distro.SelectedItem;
        bool prepare = local.IsChecked == true;
        if (report == null && Process.GetProcessesByName("ResumeTerminal").Any(IsRunning)) {
            Status("请先关闭正在使用的续端 PC 窗口，再点更新。持久终端中的任务会保留。", "");
            return;
        }
        Freeze(true);
        Status(prepare ? "正在安装客户端并准备本机终端。首次下载 zmx 可能需要一两分钟。" : "正在安装客户端和 SSH 连接服务…");
        string failure = null;
        try { await Task.Run(() => Deploy(name, prepare, report != null)); }
        catch (Exception ex) { failure = ex.Message; }
        Freeze(false);
        if (failure != null) {
            string tip = "请确认所选发行版能正常打开，并查看下方详情。";
            if (failure.Contains("Python 3.8") || failure.Contains("openssh-client"))
                tip = "缺少运行工具。在 Ubuntu 中运行 sudo apt update && sudo apt install python3 openssh-client，再重试。";
            else if (failure.Contains("__RESUME_INSTALL_ERROR__"))
                tip = "本机持久终端未能安装。可以取消勾选，仅连接远端。详细原因见下方。";
            else if (failure.Contains("WSL") && failure.Contains("互操作")) tip = "请在 WSL 中启用 Windows 互操作，并确认能访问 C 盘。";
            else if (failure.Contains("Close Resume Terminal")) tip = "请先关闭续端 PC 的窗口，再重试更新。";
            Status(tip, failure);
            primary.Content = "重试";
        } else {
            done = true;
            Control<TextBlock>("Heading").Text = "安装完成";
            Control<TextBlock>("Intro").Text = prepare ? "打开续端后，可新建本机终端或点左上角的 ＋ 连接远端。" :
                "打开续端，填写 SSH 主机地址、用户名与登录凭据，再核对主机指纹。";
            Control<Border>("Options").Visibility = Visibility.Collapsed;
            Status("已创建桌面和开始菜单快捷方式。");
            cancel.Content = "完成"; primary.Content = "打开续端";
        }
        if (report != null) { await Snapshot(done ? "installed" : "failed"); FinishTest(failure); }
    }

    bool IsRunning(Process process)
    {
        try { return String.Equals(process.MainModule.FileName, destination, StringComparison.OrdinalIgnoreCase); }
        catch (Exception) { return false; }
    }

    async Task Snapshot(string name)
    {
        await Task.Delay(160);
        window.UpdateLayout();
        var surface = (FrameworkElement)window.Content;
        var bitmap = new RenderTargetBitmap((int)Math.Ceiling(surface.ActualWidth), (int)Math.Ceiling(surface.ActualHeight), 96, 96, PixelFormats.Pbgra32);
        bitmap.Render(surface);
        var encoder = new PngBitmapEncoder();
        encoder.Frames.Add(BitmapFrame.Create(bitmap));
        using (var file = new FileStream(Path.Combine(report, name + ".png"), FileMode.CreateNew)) encoder.Save(file);
    }

    void FinishTest(string error)
    {
        exitCode = error == null ? 0 : 1;
        using (var file = new StreamWriter(new FileStream(Path.Combine(report, "status.txt"), FileMode.CreateNew)))
            file.WriteLine(error ?? "OK");
        window.Close();
    }

    [STAThread]
    public static int Main(string[] args)
    {
        bool first;
        using (var mutex = new Mutex(true, @"Local\ResumeTerminal.Setup", out first)) {
            if (!first) return 2;
            try {
                var app = new Application();
                var setup = new Setup(args);
                app.Run(setup.window);
                return setup.exitCode;
            } catch (Exception ex) {
                if (args.Length == 0) MessageBox.Show(ex.Message, "续端 PC", MessageBoxButton.OK, MessageBoxImage.Error);
                else Console.Error.WriteLine(ex);
                return 1;
            }
        }
    }
}
