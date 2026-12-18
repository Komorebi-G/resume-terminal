// SPDX-License-Identifier: GPL-3.0-or-later
using System;
using System.Collections.Generic;
using System.Linq;
using System.Text;
using System.Security.Cryptography;
using System.Diagnostics;
using System.Runtime.InteropServices;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Interop;
using System.Windows.Media;

namespace ResumeTerminal
{
    public partial class DesktopController
    {
        Window Dialog(string title, double width)
        {
            var dialog = new Window {
                Owner = Window, Title = title, Width = Math.Min(width, Window.ActualWidth),
                MaxHeight = Math.Max(380, Window.ActualHeight), SizeToContent = SizeToContent.Height,
                ResizeMode = ResizeMode.NoResize, WindowStartupLocation = WindowStartupLocation.CenterOwner,
                ShowActivated = Window.IsActive || Window.ShowActivated, ShowInTaskbar = false,
                Icon = Window.Icon, FontFamily = Window.FontFamily, FontSize = 13, UseLayoutRounding = true,
                Background = (Brush)Window.Resources["Panel"], Foreground = Window.Foreground
            };
            dialog.Resources = Window.Resources;
            // A growing form can otherwise extend below its owner on a
            // smaller display after expanding the forwarding options.
            dialog.SizeChanged += (s, e) => {
                if (!dialog.IsLoaded || dialog.ResizeMode != ResizeMode.NoResize) return;
                var top = Window.PointToScreen(new Point()).Y /
                    PresentationSource.FromVisual(Window).CompositionTarget.TransformToDevice.M22;
                double bottom = top + ((FrameworkElement)Window.Content).ActualHeight;
                if (dialog.Top + e.NewSize.Height > bottom)
                    dialog.Top = Math.Max(top - 32, bottom - e.NewSize.Height);
            };
            dialog.SourceInitialized += (s, e) => Native.DarkTitle(new WindowInteropHelper(dialog).Handle);
            return dialog;
        }

        void ShortcutDialog()
        {
            var dialog = Dialog("键盘快捷键", 446);
            var panel = new StackPanel { Margin = new Thickness(22, 12, 22, 18) };
            foreach (var pair in new[] {
                new [] { "新建终端", "Ctrl+Shift+N" }, new [] { "查找终端", "Ctrl+Shift+K" },
                new [] { "切换侧栏", "Ctrl+Shift+B" }, new [] { "端口转发", "Ctrl+Shift+P" },
                new [] { "刷新列表", "Ctrl+Shift+R" }, new [] { "断开并保留任务", "Ctrl+Shift+D" },
                new [] { "下一个 / 上一个终端", "Ctrl+Tab / Ctrl+Shift+Tab" },
                new [] { "切回上一个终端", "Alt+0" }, new [] { "按列表顺序进入", "Alt+1–9" }, new [] { "调整字号", "Ctrl+滚轮" },
                new [] { "复制选区", "Ctrl+C / Ctrl+Shift+C" },
                new [] { "粘贴文字、图片或文件", "Ctrl+V / Shift+Insert" }
            }) {
                var row = new DockPanel { Margin = new Thickness(0, 5, 0, 5) };
                var key = new Border { Style = (Style)Window.Resources["Keycap"], Child = new TextBlock { Text = pair[1] } };
                DockPanel.SetDock(key, Dock.Right); row.Children.Add(key);
                row.Children.Add(new TextBlock { Text = pair[0], VerticalAlignment = VerticalAlignment.Center });
                panel.Children.Add(row);
            }
            panel.Children.Add(new TextBlock { Text = "没有选中文字时，Ctrl+C 仍会发送给终端。", Margin = new Thickness(0, 12, 0, 0),
                Style = (Style)Window.Resources["Hint"], TextWrapping = TextWrapping.Wrap });
            dialog.Content = new ScrollViewer { Content = panel, VerticalScrollBarVisibility = ScrollBarVisibility.Auto };
            dialog.PreviewKeyDown += (s, e) => { if (e.Key == Key.Escape) dialog.Close(); };
            dialog.ShowDialog(); FocusTerminal();
        }

        bool ConfirmationDialog(string title, string message)
        {
            bool takeover = title == "接管终端", plain = title == "断开普通 SSH";
            bool destructive = plain || title == "结束终端" || title == "删除主机";
            var dialog = Dialog(title, 466);
            var owner = System.Windows.Application.Current.Windows.OfType<Window>().LastOrDefault(w => w.Owner == Window && w.IsVisible);
            if (owner != null) dialog.Owner = owner;
            var panel = new StackPanel { Margin = new Thickness(24) };
            string heading = plain ? "断开普通 SSH？" : takeover ? "在这台电脑上继续？" : title == "结束终端" ? "结束这个终端？" :
                title == "删除主机" ? "移除这台主机？" : "信任这台主机？";
            panel.Children.Add(new TextBlock { Text = heading, FontSize = 19, FontWeight = FontWeights.SemiBold,
                Margin = new Thickness(0, 0, 0, 12) });
            panel.Children.Add(new ScrollViewer { MaxHeight = Math.Max(140, dialog.MaxHeight - 220), VerticalScrollBarVisibility = ScrollBarVisibility.Auto,
                Content = new TextBlock { Text = message, TextWrapping = TextWrapping.Wrap, LineHeight = 23,
                    Foreground = (Brush)Window.Resources["Muted"] } });
            var choices = new StackPanel { Orientation = Orientation.Horizontal, HorizontalAlignment = HorizontalAlignment.Right,
                Margin = new Thickness(0, 24, 0, 0) };
            var cancel = new Button { Content = takeover ? "选择其他终端" : "取消", IsCancel = true,
                Style = (Style)Window.Resources[typeof(Button)], Margin = new Thickness(0, 0, 12, 0) };
            var accept = new Button { Content = destructive ? title : takeover ? "接管终端" : "信任并连接",
                Style = (Style)Window.Resources["Primary"] };
            if (destructive) accept.Background = (Brush)Window.Resources["Danger"];
            cancel.Click += (s, e) => dialog.DialogResult = false;
            accept.Click += (s, e) => dialog.DialogResult = true;
            choices.Children.Add(cancel); choices.Children.Add(accept); panel.Children.Add(choices); dialog.Content = panel;
            dialog.Loaded += (s, e) => cancel.Focus();
            return dialog.ShowDialog() == true;
        }


        string CheckHost(Dictionary<string, object> report)
        {
            var dialog = Dialog("主机环境检查", 526);
            var frame = new DockPanel { Margin = new Thickness(22, 20, 20, 18) };
            var panel = new StackPanel { Margin = new Thickness(0, 0, 4, 0) };
            var footer = new StackPanel { Orientation = Orientation.Horizontal, HorizontalAlignment = HorizontalAlignment.Right,
                Margin = new Thickness(0, 18, 0, 0) };
            DockPanel.SetDock(footer, Dock.Bottom); frame.Children.Add(footer);
            frame.Children.Add(new ScrollViewer { Content = panel, VerticalScrollBarVisibility = ScrollBarVisibility.Auto });
            Func<string, string> value = key => StringValue(report, key);
            var issues = value("issues").Split(',');
            bool available = value("issues") == "ok";
            panel.Children.Add(new TextBlock { Text = available ? "启用持久终端？" : "可以先用普通 SSH",
                FontSize = 20, FontWeight = FontWeights.SemiBold });
            panel.Children.Add(new TextBlock { Text = SelectedHost.DisplayName + "   ·   " + SelectedHost.Endpoint,
                Style = (Style)Window.Resources["Hint"], Margin = new Thickness(0, 6, 0, 17) });
            var list = new StackPanel();
            panel.Children.Add(new Border { Background = (Brush)Window.Resources["Input"], CornerRadius = new CornerRadius(8),
                Padding = new Thickness(14, 9, 14, 9), Child = list });
            Action<string, string, bool> line = (label, content, ok) => {
                var row = new DockPanel { Margin = new Thickness(0, 5, 0, 5) };
                row.Children.Add(new TextBlock { Text = label, Width = 104, Foreground = (Brush)Window.Resources["Muted"] });
                row.Children.Add(new TextBlock { Text = content, TextWrapping = TextWrapping.Wrap,
                    Foreground = ok ? Window.Foreground : (Brush)Window.Resources["Danger"] });
                list.Children.Add(row);
            };
            line("SSH", "已验证主机指纹并登录", true);
            if (issues.Contains("probe")) line("环境检查", "主机不支持 sh 命令、未返回检查结果或检查超时。", false);
            else {
                line("系统", value("system") + "  ·  " + value("arch"), !issues.Contains("system") && !issues.Contains("architecture"));
                line("Python", issues.Contains("python") ? "需要可用的 Python 3.8 或更高版本" : value("python"), !issues.Contains("python"));
                line("zmx", value("binary") == "existing" ? "已找到，将验证可用性" : "需要下载并校验 0.8.1", true);
                line("remote-work", value("helper") == "conflict" ? "同名文件冲突，已保留原文件" :
                    value("helper") == "missing" ? "未安装" : "已有配套，将检查更新", !issues.Contains("conflict"));
                line("服务发现", value("discovery") == "True" ? "可用" : "不可用，可手动指定端口", true);
                if (issues.Contains("home") || issues.Contains("write"))
                    line("目录权限", "请检查家目录和 ~/.local 下的目录是否可写。", false);
                var missing = issues.Except(new [] { "ok", "system", "architecture", "python", "home", "write", "conflict" }).ToList();
                if (missing.Count > 0) line("缺少命令", String.Join("、", missing), false);
            }
            Action<string> note = text => panel.Children.Add(new TextBlock { Text = text, TextWrapping = TextWrapping.Wrap,
                Foreground = (Brush)Window.Resources["Muted"], Margin = new Thickness(0, 12, 0, 0), LineHeight = 21 });
            note(available ? "启用后只在当前用户的 ~/.local 下安装或更新配套。需要下载时会从 zmx.sh 获取并校验，不使用 sudo。"
                : "持久终端需要 Linux x86_64 或 ARM64。处理上面的问题后，重新连接即可再次检查。");
            note("普通 SSH 无需安装，支持文字输入和手动转发。断开后不会保留终端。");
            string choice = "cancel";
            Action<string, string, bool> option = (code, label, primary) => {
                var button = new Button { Name = "Setup_" + code, Content = label, Margin = new Thickness(8, 0, 0, 0),
                    Style = primary ? (Style)Window.Resources["Primary"] : (Style)Window.Resources[typeof(Button)] };
                if (code == "cancel") button.IsCancel = true;
                button.Click += (s, e) => { choice = code; dialog.DialogResult = true; };
                footer.Children.Add(button);
            };
            option("cancel", "取消", false);
            option("plain", "本次普通 SSH", !available);
            if (available) option("install", "启用持久终端", true);
            dialog.Content = frame;
            dialog.ShowDialog();
            return choice;
        }

        void NewDialog(string directory = null)
        {
            if (!Ready || switching) return;
            if (Plain) { if (!IsConnected && Sessions.Count > 0) Open(Sessions[0]); return; }
            var dialog = Dialog("新建持久终端", 474);
            var panel = new StackPanel { Margin = new Thickness(24) };
            panel.Children.Add(new TextBlock { Text = SelectedHost.DisplayName, TextTrimming = TextTrimming.CharacterEllipsis,
                FontSize = 16, FontWeight = FontWeights.SemiBold, Margin = new Thickness(0, 0, 0, 17) });
            panel.Children.Add(new TextBlock { Text = "终端名称", Margin = new Thickness(0, 0, 0, 8) });
            var name = new TextBox { Name = "TerminalName", Style = (Style)Window.Resources[typeof(TextBox)] };
            WireTextClipboard(name);
            panel.Children.Add(name);
            var label = new DockPanel { Margin = new Thickness(0, 14, 0, 5) };
            var reset = new Button { Content = "主目录", Style = (Style)Window.Resources["Flat"], Foreground = (Brush)Window.Resources["Accent"],
                Padding = new Thickness(6, 2, 6, 2), FontSize = 12 };
            DockPanel.SetDock(reset, Dock.Right); label.Children.Add(reset);
            var active = ActiveSession();
            var current = new Button { Content = "当前目录", Style = reset.Style, Foreground = reset.Foreground,
                Padding = reset.Padding, FontSize = 12 };
            if (active != null && !String.IsNullOrEmpty(active.Cwd) && active.Cwd != home) {
                DockPanel.SetDock(current, Dock.Right); label.Children.Add(current);
            }
            label.Children.Add(new TextBlock { Text = "工作目录", VerticalAlignment = VerticalAlignment.Center });
            panel.Children.Add(label);
            var cwd = new TextBox { Text = directory ?? home, Style = name.Style };
            reset.Click += (s, e) => { cwd.Text = home; cwd.Focus(); cwd.CaretIndex = cwd.Text.Length; };
            current.Click += (s, e) => { cwd.Text = active.Cwd; cwd.Focus(); cwd.CaretIndex = cwd.Text.Length; };
            WireTextClipboard(cwd);
            panel.Children.Add(cwd);
            var error = new TextBlock { Foreground = (Brush)Window.Resources["Danger"], Margin = new Thickness(0, 10, 0, 14),
                MaxHeight = 60, TextTrimming = TextTrimming.CharacterEllipsis, TextWrapping = TextWrapping.Wrap };
            error.SetBinding(FrameworkElement.ToolTipProperty, new System.Windows.Data.Binding("Text") { Source = error });
            panel.Children.Add(error);
            var submit = new Button { Content = "创建并进入", Style = (Style)Window.Resources["Primary"], IsDefault = true };
            name.TextChanged += (s, e) => error.Text = "";
            cwd.TextChanged += (s, e) => error.Text = "";
            Action<bool, string> completion = (success, detail) => {
                if (success) dialog.DialogResult = true;
                else { error.Text = detail; submit.Content = "创建并进入"; submit.IsEnabled = name.IsEnabled = cwd.IsEnabled = reset.IsEnabled = current.IsEnabled = true; }
            };
            submit.Click += (s, e) => {
                if (!Ready || switching) { error.Text = "主机尚未就绪，请稍后再试。"; return; }
                var value = name.Text.Trim();
                if (String.IsNullOrWhiteSpace(value) || Encoding.UTF8.GetByteCount(value) > 64 || value.StartsWith("-") ||
                    value == "." || value == ".." || value.Any(c => c == '/' || c == '\\' || Char.IsControl(c))) {
                    error.Text = "名称需为 1–64 字节，不能含斜线或控制字符。"; return;
                }
                if (Sessions.Any(item => item.Name == value)) { error.Text = "已有同名终端，请从侧栏进入。"; return; }
                error.Text = ""; submit.IsEnabled = name.IsEnabled = cwd.IsEnabled = reset.IsEnabled = current.IsEnabled = false; submit.Content = "正在创建…";
                attachCompleted = completion;
                Attach(value, false, cwd.Text.Trim());
            };
            var choices = new StackPanel { Orientation = Orientation.Horizontal, HorizontalAlignment = HorizontalAlignment.Right };
            var cancel = new Button { Content = "取消", IsCancel = true, Margin = new Thickness(0, 0, 12, 0) };
            cancel.Click += (s, e) => dialog.DialogResult = false;
            choices.Children.Add(cancel);
            choices.Children.Add(submit); panel.Children.Add(choices); dialog.Content = panel;
            dialog.Loaded += (s, e) => name.Focus();
            dialog.Closed += (s, e) => {
                if (attachCompleted == completion) {
                    attachCompleted = null;
                    if (Ready && switching) Bridge.Send(new { action = "cancel", generation = pendingGeneration });
                }
            };
            dialog.ShowDialog();
            if (IsConnected) Terminal.Focus();
        }

        TextBox Field(string name, string value)
        {
            var box = new TextBox { Name = name, Text = value ?? "" };
            WireTextClipboard(box);
            return box;
        }

        static StackPanel Labeled(string label, FrameworkElement field)
        {
            var group = new StackPanel { Margin = new Thickness(0, 0, 0, 13) };
            group.Children.Add(new TextBlock { Text = label, Margin = new Thickness(0, 0, 0, 6) });
            System.Windows.Automation.AutomationProperties.SetName(field, label);
            group.Children.Add(field);
            return group;
        }

        static Grid Pair(FrameworkElement left, FrameworkElement right, double rightWidth)
        {
            var pair = new Grid();
            pair.ColumnDefinitions.Add(new ColumnDefinition());
            pair.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(14) });
            pair.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(rightWidth) });
            Grid.SetColumn(right, 2);
            pair.Children.Add(left); pair.Children.Add(right);
            return pair;
        }

        void HostDialog(HostProfile existing, bool showPorts = false)
        {
            if (switching) return;
            bool adding = existing == null, local = !adding && existing.Local;
            var host = existing ?? new HostProfile { Port = 22, ConfirmPorts = true };
            var dialog = Dialog(adding ? "添加 SSH 主机" : "编辑主机", 530);
            var frame = new DockPanel { Margin = new Thickness(22, 19, 14, 18) };
            var panel = new StackPanel { Margin = new Thickness(0, 0, 8, 0) };
            var fields = new ScrollViewer { Content = panel, VerticalScrollBarVisibility = ScrollBarVisibility.Auto };
            var footer = new StackPanel { Margin = new Thickness(0, 0, 8, 0) };
            DockPanel.SetDock(footer, Dock.Bottom); frame.Children.Add(footer); frame.Children.Add(fields);
            dialog.Content = frame;
            var error = new TextBlock { Foreground = (Brush)Window.Resources["Danger"], TextWrapping = TextWrapping.Wrap,
                TextTrimming = TextTrimming.CharacterEllipsis, MaxHeight = 54, Margin = new Thickness(0, 5, 0, 10) };
            footer.Children.Add(error);
            var label = Field("HostName", host.Label);
            panel.Children.Add(Labeled(local ? "连接名称" : "连接名称（可选）", label));
            var address = Field("Address", host.Address);
            var port = Field("Port", host.Port.ToString());
            var user = Field("Username", host.Username);
            var key = Field("PrivateKey", host.PrivateKey);
            bool usesKey = !String.IsNullOrEmpty(host.PrivateKey);
            var auth = new ComboBox { Name = "Authentication", ItemsSource = new[] { "密码", "私钥文件" }, SelectedIndex = usesKey ? 1 : 0 };
            var secret = new PasswordBox { Name = "Secret", Padding = new Thickness(10, 8, 10, 8),
                Background = (Brush)Window.Resources["Input"], Foreground = Window.Foreground,
                BorderBrush = (Brush)Window.Resources["Line"], CaretBrush = (Brush)Window.Resources["Accent"] };
            var plain = new CheckBox { Name = "PlainSsh", Content = "只使用普通 SSH，跳过检查和安装",
                IsChecked = host.PlainSsh, Foreground = Window.Foreground, VerticalContentAlignment = VerticalAlignment.Center,
                Margin = new Thickness(0, 1, 0, 8) };
            if (!local) {
                panel.Children.Add(Pair(Labeled("主机地址或 IP", address), Labeled("SSH 端口", port), 104));
                panel.Children.Add(Pair(Labeled("用户名", user), Labeled("登录方式", auth), 150));
                var browse = new Button { Content = "浏览…", Padding = new Thickness(8, 5, 8, 5) };
                browse.Click += (s, e) => {
                    var picker = new Microsoft.Win32.OpenFileDialog { Title = "选择 SSH 私钥", CheckFileExists = true };
                    if (picker.ShowDialog(dialog) == true) key.Text = picker.FileName;
                };
                var keyField = Labeled("私钥文件（Windows 或 WSL 路径）", Pair(key, browse, 78));
                panel.Children.Add(keyField);
                var credential = Labeled("登录密码", secret);
                panel.Children.Add(credential);
                Action authentication = () => {
                    bool file = auth.SelectedIndex == 1;
                    keyField.Visibility = file ? Visibility.Visible : Visibility.Collapsed;
                    ((TextBlock)credential.Children[0]).Text = file ? "私钥口令（可选）" : "登录密码";
                };
                authentication();
                try { secret.Password = host.Credential(); }
                catch (Exception failure) {
                    if (!(failure is CryptographicException || failure is FormatException)) throw;
                    error.Text = "无法读取保存的凭据，请重新输入。";
                }
                auth.SelectionChanged += (s, e) => { authentication(); secret.Clear(); };
                panel.Children.Add(plain);
                panel.Children.Add(new TextBlock { Text = "默认先检查主机，确认后再安装。普通 SSH 不保留终端，支持手动转发。",
                    Foreground = (Brush)Window.Resources["Muted"], FontSize = 12, TextWrapping = TextWrapping.Wrap,
                    Margin = new Thickness(0, 0, 0, 14) });
            }
            panel.Children.Add(new Border { Background = (Brush)Window.Resources["Line"], Height = 1 });
            var toggle = new Button { Name = "PortOptions", Style = (Style)Window.Resources["Flat"],
                Foreground = (Brush)Window.Resources["Accent"], HorizontalAlignment = HorizontalAlignment.Left,
                Padding = new Thickness(0, 10, 8, 8), Margin = new Thickness(0, 4, 0, 0) };
            panel.Children.Add(toggle);
            var options = new StackPanel();
            var discover = DiscoveryMode(host);
            if (!local) {
                discover.IsEnabled = plain.IsChecked != true;
                plain.Checked += (s, e) => discover.IsEnabled = false;
                plain.Unchecked += (s, e) => discover.IsEnabled = true;
            }
            options.Children.Add(Labeled("开发服务", discover));
            var fixedPorts = Field("ForwardPorts", host.ForwardPorts);
            var ignored = Field("IgnoredPorts", host.IgnoredPorts);
            options.Children.Add(Pair(Labeled("固定转发端口", fixedPorts), Labeled("忽略端口", ignored), 222));
            options.Children.Add(new TextBlock { Text = "例如 3000, 8080:18080。冒号后指定本机端口，固定规则优先于忽略列表。",
                TextWrapping = TextWrapping.Wrap, Style = (Style)Window.Resources["Hint"] });
            panel.Children.Add(options);
            Action<bool> expand = open => {
                toggle.Content = open ? "▾   端口转发设置" : "▸   端口转发设置";
                options.Visibility = open ? Visibility.Visible : Visibility.Collapsed;
                if (open && dialog.IsLoaded) { dialog.UpdateLayout(); fields.ScrollToEnd(); }
            };
            expand(showPorts || local);
            toggle.Click += (s, e) => expand(options.Visibility != Visibility.Visible);
            var actions = new DockPanel();
            footer.Children.Add(actions);
            var save = new Button { Content = adding ? "保存并连接" : "保存", IsDefault = true, Style = (Style)Window.Resources["Primary"] };
            var cancel = new Button { Content = "取消", IsCancel = true, Margin = new Thickness(0, 0, 10, 0) };
            DockPanel.SetDock(save, Dock.Right); actions.Children.Add(save);
            DockPanel.SetDock(cancel, Dock.Right); actions.Children.Add(cancel);
            if (!local && !adding) {
                var remove = new Button { Content = "删除主机…", Style = (Style)Window.Resources["Flat"],
                    Foreground = (Brush)Window.Resources["Danger"], HorizontalAlignment = HorizontalAlignment.Left };
                remove.Click += (s, e) => {
                    if (!Confirm("删除主机", "只删除“" + host.DisplayName + "”的本机连接配置，主机上的终端和任务会保留。")) return;
                    var fallback = settings.Hosts.FirstOrDefault(item => item.Id != host.Id);
                    if (fallback == null) { error.Text = "请先添加其他连接。"; return; }
                    SelectHost(fallback.Id);
                    if (SelectedHost != fallback) return;
                    HostLink link;
                    if (hostLinks.TryGetValue(host.Id, out link)) { hostLinks.Remove(host.Id); link.Client.Dispose(); }
                    settings.Hosts.Remove(host); ReloadHosts(); PersistProfiles(); dialog.DialogResult = true;
                };
                actions.Children.Add(remove);
            } else actions.Children.Add(new Border());
            save.Click += (s, e) => {
                int number;
                if (!Int32.TryParse(port.Text.Trim(), out number) || (!local && (number < 1 || number > 65535))) {
                    error.Text = "SSH 端口需为 1–65535。"; port.Focus(); return;
                }
                if (!local && auth.SelectedIndex == 1 && String.IsNullOrWhiteSpace(key.Text)) {
                    error.Text = "请选择私钥文件。"; key.Focus(); return;
                }
                try {
                    ForwardRule.Parse(fixedPorts.Text); PortForwards.Parse(ignored.Text);
                } catch (ArgumentException detail) { expand(true); error.Text = detail.Message; return; }
                try {
                    SaveHost(new HostProfile { Id = host.Id, Label = label.Text.Trim(), Local = local, Port = number,
                        Address = address.Text.Trim(), Username = user.Text.Trim(),
                        PrivateKey = auth.SelectedIndex == 1 ? key.Text.Trim() : "",
                        Secret = HostProfile.Protect(secret.Password), LastSession = host.LastSession, PlainSsh = plain.IsChecked == true,
                        DiscoverPorts = discover.SelectedIndex != 2, ConfirmPorts = discover.SelectedIndex == 1, ForwardPorts = fixedPorts.Text, IgnoredPorts = ignored.Text });
                    dialog.DialogResult = true;
                } catch (Exception detail) { error.Text = detail.Message; }
            };
            dialog.Loaded += (s, e) => {
                if (showPorts) { fields.ScrollToEnd(); fixedPorts.Focus(); }
                else if (adding) address.Focus();
                else label.Focus();
            };
            dialog.ShowDialog(); FocusTerminal();
        }
    }
}
