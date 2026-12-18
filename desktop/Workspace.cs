// SPDX-License-Identifier: GPL-3.0-or-later
using System;
using System.Collections.Generic;
using System.Linq;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Controls.Primitives;
using System.Windows.Input;
using System.Windows.Media;
using System.Windows.Shapes;

namespace ResumeTerminal
{
    public partial class DesktopController
    {
        const double DefaultSidebarWidth = 278;
        bool revealActive, loadingList, connectingHost, waitingForHost;
        string welcomeNote, hostDevice, previousName;

        void Show(string name, bool value)
        {
            Control<UIElement>(name).Visibility = value ? Visibility.Visible : Visibility.Collapsed;
        }

        void InitializeWorkspace()
        {
            // The native terminal is a separate child HWND. Menu content must
            // live in a popup to stay above it, even when the sidebar is hidden.
            var menu = Control<Popup>("MoreMenu");
            Click("MoreButton", (s, e) => {
                var active = ActiveSession();
                bool hasPath = active != null && !String.IsNullOrEmpty(active.Cwd);
                Show("SessionMenu", !Plain && Ready && active != null);
                Enable("SameDirectory", hasPath && !switching);
                Enable("CopyDirectory", hasPath);
                Control<Button>("MenuPin").Content = active != null && active.Pinned ? "取消置顶" : "置顶终端";
                menu.IsOpen = !menu.IsOpen;
                if (menu.IsOpen) Control<Button>("MenuSearch").Focus();
            });
            menu.Child.PreviewKeyDown += (s, e) => {
                if (e.Key == Key.Escape) { menu.IsOpen = false; e.Handled = true; FocusTerminal(); }
            };
            // Close before entering any modal loop.
            Action<string, Action> command = (name, run) => Click(name, (s, e) => { menu.IsOpen = false; run(); });
            command("MenuSearch", FocusSearch);
            command("MenuForward", ForwardDialog);
            command("MenuHelp", ShortcutDialog);
            command("MenuPin", () => TogglePin(ActiveSession()));
            command("SameDirectory", () => {
                var active = ActiveSession();
                if (active != null) NewDialog(active.Cwd);
            });
            command("CopyDirectory", () => {
                var active = ActiveSession();
                if (active != null && !String.IsNullOrEmpty(active.Cwd)) CopyText(active.Cwd, "已复制工作目录");
                FocusTerminal();
            });
            command("KillButton", Kill);
            Click("PreviousButton", (s, e) => ReturnToPrevious());
            Click("HelpButton", (s, e) => ShortcutDialog());
            Click("SidebarButton", (s, e) => ToggleSidebar());
            Click("ClearSearch", (s, e) => { search.Clear(); search.Focus(); });
            Click("WelcomeSearch", (s, e) => FocusSearch());
            Click("WelcomeHost", (s, e) => HostDialog(Ready || waitingForHost ? null : SelectedHost));
            Click("WelcomeNew", (s, e) => NewDialog());
            Click("QuickNew", (s, e) => NewDialog());
            Click("ZoomIn", (s, e) => SetFontSize(FontSize + 1));
            Click("ZoomOut", (s, e) => SetFontSize(FontSize - 1));
            Click("FontSizeButton", (s, e) => SetFontSize(12));
            var grip = Control<Thumb>("SideGrip");
            grip.DragDelta += (s, e) => {
                settings.SidebarWidth = LimitWidth(Control<ColumnDefinition>("SideColumn").ActualWidth + e.HorizontalChange);
                LayoutSidebar();
            };
            grip.MouseDoubleClick += (s, e) => { settings.SidebarWidth = DefaultSidebarWidth; LayoutSidebar(); };
            Window.SizeChanged += (s, e) => LayoutSidebar();
            hostPicker.PreviewMouseWheel += (s, e) => { if (!hostPicker.IsDropDownOpen) e.Handled = true; };
            hostPicker.PreviewKeyDown += (s, e) => {
                if (!hostPicker.IsDropDownOpen && (e.Key == Key.Down || e.Key == Key.Up)) {
                    hostPicker.IsDropDownOpen = true; e.Handled = true;
                }
            };
            UpdateZoom();
            LayoutSidebar();
        }

        void ReturnToPrevious()
        {
            var previous = Sessions.FirstOrDefault(item => item.Name == previousName);
            if (previous != null && !switching) Open(previous);
        }

        void FocusTerminal()
        {
            if (IsConnected && Window.IsEnabled) Terminal.Focus();
        }

        double LimitWidth(double width)
        {
            double windowWidth = Window.ActualWidth > 0 ? Window.ActualWidth : Window.Width;
            return Math.Max(228, Math.Min(Math.Min(480, windowWidth - 480), width));
        }

        void LayoutSidebar()
        {
            bool show = !settings.SidebarHidden;
            double width = settings.SidebarWidth >= 228 ? settings.SidebarWidth : DefaultSidebarWidth;
            var side = Control<ColumnDefinition>("SideColumn");
            side.Width = new GridLength(show ? LimitWidth(width) : 0);
            Show("Sidebar", show);
            Show("SideGrip", show);
            Show("QuickNew", !show && !Plain);
        }

        void ToggleSidebar()
        {
            settings.SidebarHidden = !settings.SidebarHidden;
            LayoutSidebar();
            FocusTerminal();
        }

        void FocusSearch()
        {
            if (settings.SidebarHidden) { settings.SidebarHidden = false; LayoutSidebar(); Window.UpdateLayout(); }
            search.Focus(); search.SelectAll();
        }

        int FontSize { get { return settings.FontSize >= 8 && settings.FontSize <= 32 ? settings.FontSize : 12; } }
        void UpdateZoom()
        {
            Control<Button>("FontSizeButton").Content = FontSize + " pt";
            Enable("ZoomIn", FontSize < 32); Enable("ZoomOut", FontSize > 8);
        }

        void SetFontSize(int requested, bool focus = true)
        {
            int size = Math.Max(8, Math.Min(32, requested));
            if (size != FontSize) {
                settings.FontSize = size;
                Theme(); Resize(); UpdateZoom();
            }
            if (focus) FocusTerminal();
        }

        Session ActiveSession() { return Sessions.FirstOrDefault(item => item.Name == ActiveName); }

        void TogglePin(Session session)
        {
            if (session == null || !Sessions.Contains(session)) return;
            var pins = SelectedHost.PinnedSessions ?? (SelectedHost.PinnedSessions = new List<string>());
            if (!pins.Remove(session.Name)) pins.Insert(0, session.Name);
            RenderList();
            sessionList.ScrollIntoView(session);
            PersistProfiles();
            FocusTerminal();
        }

        void RenderList()
        {
            var terms = search.Text.Split((char[])null, StringSplitOptions.RemoveEmptyEntries);
            var pins = SelectedHost.PinnedSessions ?? new List<string>();
            foreach (var item in Sessions) {
                item.Current = IsConnected && item.Name == ActiveName;
                item.Pinned = pins.Contains(item.Name);
            }
            var visible = Sessions.Where(item => terms.All(term => item.SearchText.IndexOf(term, StringComparison.OrdinalIgnoreCase) >= 0))
                .OrderBy(item => item.Pinned ? pins.IndexOf(item.Name) : Int32.MaxValue).ToList();
            for (int i = 0; i < visible.Count; i++) visible[i].Shortcut = i < 9 ? "Alt+" + (i + 1) : "";
            // Diff in place so background refresh never steals focus or scroll.
            for (int i = visibleSessions.Count - 1; i >= 0; i--)
                if (!visible.Contains(visibleSessions[i])) visibleSessions.RemoveAt(i);
            for (int i = 0; i < visible.Count; i++) {
                int index = visibleSessions.IndexOf(visible[i]);
                if (index < 0) visibleSessions.Insert(i, visible[i]);
                else if (index != i) visibleSessions.Move(index, i);
            }
            var active = visible.FirstOrDefault(item => item.Name == ActiveName);
            if (sessionList.SelectedItem == null || revealActive) sessionList.SelectedItem = active;
            if (revealActive && active != null) {
                revealActive = false; sidebarScroll.Cancel(); sessionList.ScrollIntoView(active);
            }
            Show("ClearSearch", search.Text.Length > 0);
            Show("SearchHint", search.Text.Length == 0);
            Text("CountLabel", "终端   " + (terms.Length > 0 ? visible.Count + " / " : "") + Sessions.Count);
            Show("NoSessions", visible.Count == 0);
            Text("NoSessions", connectingHost || loadingList ? "正在读取终端…" :
                !Ready ? "连接后显示终端" : terms.Length == 0 ? "还没有终端" : "没有匹配的终端\n试试目录、设备或其他关键词");
        }

        void RenderWorkspace()
        {
            var active = ActiveSession();
            bool connected = IsConnected;
            bool loaded = Ready && !loadingList;
            bool ended = loaded && active == null && ActiveName != null && Connection != null && !switching;
            bool resume = loaded && active != null && !connected;
            bool failed = !Ready && !connectingHost && !waitingForHost;
            bool ready = Ready && !switching;
            string host = waitingForHost ? "添加 SSH 主机" : SelectedHost.DisplayName;
            Window.Title = (connected ? ActiveName + "  ·  " : "") + host + "  —  续端";
            bool canReturn = connected && Sessions.Any(item => item.Name == previousName);
            Show("PreviousButton", canReturn);
            if (canReturn) {
                Text("PreviousName", previousName);
                Control<Button>("PreviousButton").ToolTip = "切回 " + previousName + " · Alt+0";
                Enable("PreviousButton", !switching);
            }
            Show("StartPage", !connected);
            Show("ConnectedActions", connected);
            Show("ZoomControls", connected);
            Enable("RefreshButton", Ready);
            Show("NewButton", !Plain && !waitingForHost);
            Enable("NewButton", ready && !Plain);
            Control<Button>("DetachButton").ToolTip = Plain ? "断开普通 SSH · 临时终端将结束" : "断开连接并释放端口，保留任务 · Ctrl+Shift+D";
            Control<Button>("PasteButton").ToolTip = Plain ? "粘贴文字 · Ctrl+V" : "粘贴文字、截图或文件 · Ctrl+V";
            Show("QuickNew", settings.SidebarHidden && !Plain);
            Enable("QuickNew", ready && !Plain);
            Enable("WelcomeNew", ready);
            Enable("ForwardButton", Ready);
            Enable("MenuForward", Ready);
            Enable("DetachButton", connected && !switching);
            Enable("KillButton", !Plain && active != null && ready);
            Enable("AddHostButton", !switching);
            Enable("EditHostButton", !switching);
            hostPicker.IsEnabled = !switching;
            Text("HostLabel", waitingForHost ? "等待连接" : failed ? "主机已断开" : !Ready ? "正在连接" : (SelectedHost.Local ? "WSL" : "SSH") + "  ·  " + hostDevice);
            Control<Ellipse>("HostDot").Fill = (Brush)Window.Resources[failed ? "Danger" : Ready ? "Accent" : "Muted"];
            Text("CurrentName", connected ? ActiveName : host);
            Text("CurrentSubtitle", connected ? active == null ? "正在恢复终端…" : active.Summary :
                waitingForHost ? "使用主机地址和账户登录" : failed ? SelectedHost.Endpoint : !Ready ? "正在连接主机…" : ended ? "终端已结束" :
                resume ? "上次使用  ·  " + ActiveName : loadingList ? "正在读取终端…" : SelectedHost.Endpoint);
            if (connected) return;
            Show("ReconnectButton", failed || resume);
            Enable("ReconnectButton", !switching);
            Control<Button>("ReconnectButton").Content = failed ? "重新连接主机" : "进入  " + ActiveName;
            if (Plain && loaded) Control<Button>("ReconnectButton").Content = "重新打开普通 SSH";
            Show("WelcomeNew", loaded && !Plain);
            Show("WelcomeSearch", !Plain && loaded && Sessions.Count > 0);
            Show("WelcomeHost", waitingForHost || failed || (loaded && !resume));
            Text("WelcomeHostLabel", failed ? "编辑主机设置" : "添加 SSH 主机");
            Text("WelcomeHeading", waitingForHost ? "连接第一台主机" : failed ? "无法连接主机" : !loaded ? "正在连接…" :
                Plain ? "普通 SSH" : ended ? "终端已结束" : resume ? "继续上次的工作" : Sessions.Count == 0 ? "新建第一个终端" : "选择一个终端");
            Text("WelcomeMessage", !String.IsNullOrEmpty(welcomeNote) ? welcomeNote :
                !loaded ? "正在读取 " + host + " 的终端列表。" :
                ended ? "可以选择其他终端，或在这台主机上新建终端。" :
                resume ? active.Clients > 0 ? active.Device + " 正在使用，进入前会询问是否接管。" : active.Summary :
                Sessions.Count == 0 ? "关闭窗口后，任务仍会在主机上运行。下次可以从电脑或手机继续。" :
                "这台主机上有 " + Sessions.Count + " 个持久终端。按 Alt+1–9 可直接进入对应终端。");
        }

        void SetupForwards()
        {
            var source = Bridge;
            if (source.Forwards != null) source.Forwards.Dispose();
            var forwards = source.Forwards = new PortForwards(source, !Plain);
            Action update = () => {
                if (!closing && Bridge == source && source.Forwards == forwards)
                    Text("ForwardCount", forwards.Paused ? "已暂停" : forwards.Entries.Count(entry => entry.Error == null).ToString());
            };
            forwards.Changed += () => Window.Dispatcher.BeginInvoke(update);
            forwards.Configure(SelectedHost);
            update();
        }
    }
}
