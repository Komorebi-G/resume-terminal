// SPDX-License-Identifier: GPL-3.0-or-later
using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Linq;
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
        Window forwardWindow;

        static ComboBox DiscoveryMode(HostProfile host)
        {
            return new ComboBox { Name = "Discovery", ItemsSource = new[] { "自动转发", "仅列出服务", "关闭发现" },
                SelectedIndex = !host.DiscoverPorts ? 2 : host.ConfirmPorts ? 1 : 0,
                ToolTip = "固定规则不受发现方式影响。切换到仅列出或关闭发现会释放自动转发的端口。" };
        }

        public void ForwardDialog()
        {
            if (!Ready || Bridge == null || Bridge.Forwards == null) return;
            if (forwardWindow != null && forwardWindow.IsVisible) {
                forwardWindow.WindowState = WindowState.Normal;
                if (Window.IsActive) forwardWindow.Activate();
                return;
            }
            var forwards = Bridge.Forwards;
            var dialog = forwardWindow = Dialog("端口转发", 734);
            dialog.SizeToContent = SizeToContent.Manual;
            dialog.Height = Math.Min(dialog.MaxHeight, 562);
            dialog.MinWidth = 620; dialog.MinHeight = 378;
            dialog.ResizeMode = ResizeMode.CanResize;
            Func<string, Brush> color = key => (Brush)Window.Resources[key];
            Func<string, Button> flat = text => new Button {
                Content = text, Style = (Style)Window.Resources["Flat"], VerticalAlignment = VerticalAlignment.Center };
            Func<string, TextBlock> hint = text => new TextBlock { Text = text, Style = (Style)Window.Resources["Hint"] };
            var frame = new DockPanel { Margin = new Thickness(20, 16, 20, 14) };
            var top = new DockPanel { Margin = new Thickness(0, 0, 0, 18) };
            DockPanel.SetDock(top, Dock.Top); frame.Children.Add(top);
            var edit = flat("主机设置");
            var pause = flat("暂停全部"); pause.Name = "PauseAll";
            var refresh = flat("刷新"); refresh.ToolTip = "重新发现开发服务 · F5";
            foreach (var button in new[] { edit, pause, refresh }) { DockPanel.SetDock(button, Dock.Right); top.Children.Add(button); }
            var mode = DiscoveryMode(SelectedHost);
            if (Plain) mode.Visibility = Visibility.Collapsed;
            mode.Width = 136; mode.Margin = new Thickness(0, 0, 6, 0); mode.VerticalAlignment = VerticalAlignment.Center;
            DockPanel.SetDock(mode, Dock.Right); top.Children.Add(mode);
            mode.SelectionChanged += (s, e) => {
                if (Bridge == null || Bridge.Forwards != forwards) return;
                SelectedHost.DiscoverPorts = mode.SelectedIndex != 2;
                SelectedHost.ConfirmPorts = mode.SelectedIndex == 1;
                forwards.Configure(SelectedHost); PersistProfiles();
            };
            var header = new StackPanel();
            var title = new TextBlock { FontWeight = FontWeights.SemiBold, FontSize = 16, TextTrimming = TextTrimming.CharacterEllipsis };
            var status = hint(""); status.Margin = new Thickness(0, 4, 0, 0);
            header.Children.Add(title); header.Children.Add(status); top.Children.Add(header);
            var addBar = new DockPanel();
            DockPanel.SetDock(addBar, Dock.Top); frame.Children.Add(addBar);
            var input = Field("ForwardInput", "");
            input.ToolTip = "多个远端端口可用逗号分隔，也可粘贴 3000:13000, 8080";
            var local = Field("LocalPort", "");
            local.ToolTip = "留空时优先用同号端口，占用时自动分配。指定后严格使用这个端口。";
            var save = new CheckBox { Name = "SaveForward", Content = "下次也转发", Foreground = Window.Foreground,
                VerticalContentAlignment = VerticalAlignment.Center, VerticalAlignment = VerticalAlignment.Center,
                Margin = new Thickness(15, 11, 15, 0), ToolTip = "将规则保存在这台主机的固定转发列表中" };
            var add = new Button { Name = "ApplyForward", Content = "添加转发", IsDefault = true,
                Style = (Style)Window.Resources["Primary"], VerticalAlignment = VerticalAlignment.Center, Margin = new Thickness(0, 11, 0, 0) };
            DockPanel.SetDock(add, Dock.Right); addBar.Children.Add(add);
            DockPanel.SetDock(save, Dock.Right); addBar.Children.Add(save);
            addBar.Children.Add(Pair(Labeled("远端端口", input), Labeled("本机端口（留空自动）", local), 170));
            var feedback = new DockPanel { Margin = new Thickness(0, 0, 0, 10) };
            var cancel = flat("取消修改"); cancel.Visibility = Visibility.Collapsed;
            DockPanel.SetDock(cancel, Dock.Right); feedback.Children.Add(cancel);
            var result = hint(""); result.MinHeight = 22; result.TextWrapping = TextWrapping.Wrap;
            feedback.Children.Add(result); DockPanel.SetDock(feedback, Dock.Top); frame.Children.Add(feedback);
            var bottom = hint("仅监听 127.0.0.1   ·   停止转发会释放本机端口，远端服务继续运行");
            bottom.Margin = new Thickness(0, 12, 0, 0); DockPanel.SetDock(bottom, Dock.Bottom); frame.Children.Add(bottom);
            var rows = new StackPanel { Margin = new Thickness(14, 0, 10, 0) };
            var scroll = new ScrollViewer { Content = rows, VerticalScrollBarVisibility = ScrollBarVisibility.Auto };
            frame.Children.Add(new Border { Background = color("Input"), CornerRadius = new CornerRadius(8), Child = scroll });

            Action<string, string> report = (text, brush) => {
                result.Text = text; result.ToolTip = text; result.Foreground = color(brush);
            };
            ForwardEntry editing = null;
            Action reset = () => {
                editing = null; input.IsReadOnly = false; input.Clear(); local.Clear(); save.IsChecked = false;
                add.Content = "添加转发"; cancel.Visibility = Visibility.Collapsed;
                report("多个端口可用逗号分隔。例如 3000, 8080:18080", "Muted");
            };
            reset();
            cancel.Click += (s, e) => { reset(); input.Focus(); };
            add.Click += (s, e) => {
                if (forwards.Paused || Bridge == null || Bridge.Forwards != forwards) return;
                try {
                    var rules = ForwardRule.Parse(input.Text);
                    if (rules.Count == 0) { report("请填写远端端口。", "Danger"); input.Focus(); return; }
                    if (!String.IsNullOrWhiteSpace(local.Text)) {
                        if (rules.Count != 1 || rules[0].Local != 0) {
                            report("填写本机端口时，请在左侧只填一个远端端口。", "Danger"); return;
                        }
                        rules[0] = new ForwardRule(rules[0].Remote, ForwardRule.Port(local.Text.Trim()));
                    }
                    bool remember = save.IsChecked == true;
                    var saved = ForwardRule.Parse(SelectedHost.ForwardPorts);
                    var failures = new List<string>();
                    var success = new List<ForwardEntry>();
                    foreach (var rule in rules.OrderBy(r => r.Local == 0)) {
                        var previous = saved.FirstOrDefault(r => r.Remote == rule.Remote);
                        if (previous != null && editing == null && !remember) {
                            failures.Add("远端 " + rule.Remote + " 已固定，请点列表中的“修改”。"); continue;
                        }
                        if (remember && rule.Local != 0 && saved.Any(r => r.Remote != rule.Remote && r.Local == rule.Local)) {
                            failures.Add("本机 " + rule.Local + " 已分配给其他固定规则。"); continue;
                        }
                        var started = forwards.Start(rule.Remote, editing == null ? "localhost" : editing.Host, local: rule.Local);
                        if (started.Error != null) {
                            failures.Add(started.Error + (forwards.Entries.Any(p => p.RemotePort == rule.Remote && p.Error == null)
                                ? " 原转发保持运行。" : ""));
                            continue;
                        }
                        success.Add(started);
                        if (previous != null) saved.Remove(previous);
                        if (remember) saved.Add(rule);
                    }
                    if (success.Count > 0) {
                        var serialized = String.Join(", ", saved);
                        if ((SelectedHost.ForwardPorts ?? "") != serialized) {
                            SelectedHost.ForwardPorts = serialized;
                            forwards.UpdateSaved(saved);
                            PersistProfiles();
                        }
                    }
                    if (failures.Count > 0) {
                        report(String.Join("  ", failures.Distinct().Take(2)), "Danger"); local.Focus(); local.SelectAll(); return;
                    }
                    reset();
                    report((remember ? "已保存并转发" : "已转发") + (success.Count == 1 ?
                        "   " + success[0].RemotePort + "  →  " + success[0].Url : " " + success.Count + " 个端口"), "Accent");
                    input.Focus();
                } catch (ArgumentException failure) { report(failure.Message, "Danger"); }
            };
            edit.Click += (s, e) => { dialog.Close(); HostDialog(SelectedHost, true); };
            refresh.Click += (s, e) => forwards.Refresh();
            pause.Click += (s, e) => {
                if (forwards.Paused) forwards.Resume(); else forwards.Pause();
                reset();
            };
            Func<DockPanel, string, Button> action = (row, text) => {
                var button = flat(text); DockPanel.SetDock(button, Dock.Right); row.Children.Add(button); return button;
            };
            string last = null;
            Action render = () => {
                if (!Ready || Bridge == null || Bridge.Forwards != forwards) { dialog.Close(); return; }
                bool paused = forwards.Paused;
                pause.Content = paused ? "恢复转发" : "暂停全部";
                pause.Foreground = paused ? color("Accent") : Window.Foreground;
                refresh.IsEnabled = !Plain && !paused && SelectedHost.DiscoverPorts;
                addBar.IsEnabled = !paused;
                status.Text = forwards.Status; status.ToolTip = status.Text;
                var entries = forwards.Entries;
                var stopped = forwards.Stopped;
                var fixedPorts = ForwardRule.Parse(SelectedHost.ForwardPorts).Select(r => r.Remote).ToList();
                var candidates = forwards.Candidates.Where(c => !entries.Any(p => p.RemotePort == c.RemotePort)).ToList();
                title.Text = SelectedHost.DisplayName + "  ·  " + entries.Count(entry => entry.Error == null) + " 个转发";
                title.ToolTip = title.Text;
                // Keep row focus and scroll position on unchanged discovery polls.
                var fingerprint = paused + "|" + String.Join(",", fixedPorts) + "|" + String.Join("|",
                    entries.Concat(candidates).Concat(stopped).Select(entry => entry.RemotePort + ":" + entry.LocalPort +
                    ":" + entry.Automatic + ":" + entry.Host + ":" + entry.Process + ":" + entry.Error + ":" + entry.RuleIssue + ":" + entry.LastIssue)) +
                    "|" + entries.Count + "/" + stopped.Count;
                if (fingerprint == last) return;
                last = fingerprint;
                rows.Children.Clear();
                if (paused || entries.Count + candidates.Count + stopped.Count == 0) {
                    var empty = hint(paused ? "转发已暂停。点击右上角“恢复转发”重新监听。" : "暂无转发。输入远端端口即可开始。");
                    empty.Margin = new Thickness(0, 48, 0, 48); empty.HorizontalAlignment = HorizontalAlignment.Center;
                    rows.Children.Add(empty);
                }
                if (paused) return;
                foreach (var entry in entries.OrderByDescending(e => e.Error != null).ThenByDescending(e => fixedPorts.Contains(e.RemotePort))) {
                    var row = new DockPanel { Margin = new Thickness(0, 11, 0, 11) };
                    var stop = action(row, "停止"); stop.Name = "Stop" + entry.RemotePort;
                    stop.Foreground = color("Danger");
                    stop.Click += (s, e) => {
                        forwards.Stop(entry.RemotePort);
                        if (editing == entry) reset();
                        report("已停止 " + entry.RemotePort + "，本次连接不会自动重新添加。", "Muted");
                    };
                    bool pinned = fixedPorts.Contains(entry.RemotePort);
                    var change = action(row, "修改"); change.Name = "Change" + entry.RemotePort;
                    change.Click += (s, e) => {
                        editing = entry; input.Text = entry.RemotePort.ToString(); input.IsReadOnly = true;
                        local.Text = entry.RequestedPort == 0 ? "" : entry.RequestedPort.ToString();
                        save.IsChecked = pinned; add.Content = "应用修改"; cancel.Visibility = Visibility.Visible;
                        report(pinned ? "取消勾选可改为仅本次转发。改端口会断开该转发的现有连接。" :
                            "输入新的本机端口。保留空白时优先使用同号端口。", "Muted");
                        local.Focus(); local.SelectAll();
                    };
                    if (entry.Error == null) {
                        action(row, "复制").Click += async (s, e) => {
                            try {
                                await ClipboardAccess(() => { WindowsClipboard.SetText(new WindowInteropHelper(dialog).Handle, entry.Url); return true; });
                                report("已复制 " + entry.Url, "Accent");
                            } catch (ExternalException) { report("剪贴板正在使用，请稍后再复制。", "Danger"); }
                        };
                        var open = action(row, "打开"); open.Foreground = color("Accent");
                        open.Click += (s, e) => {
                            try { Process.Start(new ProcessStartInfo(entry.Url) { UseShellExecute = true }); }
                            catch (System.ComponentModel.Win32Exception) { report("无法打开浏览器，请复制地址。", "Danger"); }
                        };
                    } else {
                        action(row, "重试").Click += (s, e) => forwards.Start(entry.RemotePort, entry.Host,
                            entry.Automatic, entry.Process, entry.RequestedPort);
                    }
                    string source = pinned ? "固定" : entry.Automatic ? "自动发现  " + entry.Process : "本次手动";
                    var info = new StackPanel();
                    var address = new TextBlock {
                        Text = entry.RemotePort + "   →   " + (entry.Error == null ? "127.0.0.1:" + entry.LocalPort : "未能监听"),
                        Foreground = entry.Error == null ? Window.Foreground : color("Danger"),
                        TextTrimming = TextTrimming.CharacterEllipsis, FontFamily = new FontFamily("Cascadia Mono, Consolas"),
                        FontWeight = FontWeights.SemiBold, FontSize = 14 };
                    info.Children.Add(address);
                    var details = hint(entry.Error ?? entry.RuleIssue ?? entry.LastIssue ?? (source +
                        (entry.RequestedPort == 0 && entry.LocalPort != entry.RemotePort ? "   ·   同号不可用，已自动分配" : "")));
                    if (entry.Error != null || entry.LastIssue != null || entry.RuleIssue != null) details.Foreground = color("Danger");
                    details.ToolTip = details.Text; details.Margin = new Thickness(0, 4, 0, 0); info.Children.Add(details);
                    row.Children.Add(info);
                    rows.Children.Add(new Border { BorderBrush = color("Line"), BorderThickness = new Thickness(0, 0, 0, 1), Child = row });
                }
                foreach (var item in candidates.Concat(stopped)) {
                    bool restart = stopped.Contains(item);
                    var row = new DockPanel { Margin = new Thickness(0, 5, 0, 5) };
                    var start = action(row, restart ? "重新转发" : "确认转发"); start.Name = "Start" + item.RemotePort;
                    start.Click += (s, e) => {
                        var entry = forwards.Start(item.RemotePort, item.Host, item.Automatic, item.Process, item.RequestedPort);
                        report(entry.Error ?? ("已转发至 " + entry.Url), entry.Error == null ? "Accent" : "Danger");
                    };
                    row.Children.Add(hint("远端 " + item.RemotePort + "   ·   " +
                        (restart ? "已停止" : String.IsNullOrEmpty(item.Process) ? "未识别进程" : item.Process)));
                    rows.Children.Add(row);
                }
            };
            Action changed = () => dialog.Dispatcher.BeginInvoke(new Action(() => { if (dialog.IsVisible) render(); }));
            forwards.Changed += changed;
            dialog.Closed += (s, e) => { forwards.Changed -= changed; if (forwardWindow == dialog) forwardWindow = null; };
            dialog.Content = frame;
            dialog.PreviewKeyDown += (s, e) => {
                if (e.Key == Key.Escape) { if (editing != null) reset(); else dialog.Close(); e.Handled = true; }
                if (e.Key == Key.F5) { forwards.Refresh(); e.Handled = true; }
            };
            dialog.Loaded += (s, e) => { render(); input.Focus(); };
            dialog.Show();
        }
    }
}
