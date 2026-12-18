// SPDX-License-Identifier: GPL-3.0-or-later
using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Runtime.InteropServices;
using System.Text;
using System.Threading.Tasks;
using System.Web.Script.Serialization;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Interop;
using System.Windows.Markup;
using System.Windows.Media;
using System.Windows.Threading;
using Microsoft.Terminal.Wpf;
using System.Reflection;
using System.Collections.ObjectModel;
using System.Collections.Concurrent;
using System.ComponentModel;
using System.Threading;
using System.Windows.Controls.Primitives;
using System.Windows.Media.Imaging;
using System.Security.Cryptography;

[assembly: AssemblyTitle("续端 PC")]
[assembly: AssemblyVersion("0.4.0.0")]
[assembly: AssemblyFileVersion("0.4.0.0")]

namespace ResumeTerminal
{
    public class HostProfile
    {
        public string Id { get; set; }
        public string Label { get; set; }
        public string Address { get; set; }
        public int Port { get; set; }
        public string Username { get; set; }
        public string PrivateKey { get; set; }
        public string Secret { get; set; }
        public bool Local { get; set; }
        public bool PlainSsh { get; set; }
        public string LastSession { get; set; }
        public List<string> PinnedSessions { get; set; }
        [System.Web.Script.Serialization.ScriptIgnore]
        public string Endpoint { get { return Local ? "本地连接" : String.IsNullOrWhiteSpace(Label) ? "SSH  ·  端口 " + Port : Username + "@" + Address + ":" + Port; } }
        public string ForwardPorts { get; set; }
        public string IgnoredPorts { get; set; }
        public bool DiscoverPorts { get; set; }
        public bool ConfirmPorts { get; set; }
        public HostProfile() { DiscoverPorts = true; }
        [System.Web.Script.Serialization.ScriptIgnore]
        public string DisplayName { get { return !String.IsNullOrWhiteSpace(Label) ? Label : Local ? "本机 WSL" : Username + "@" + Address; } }
        public static string Protect(string value)
        {
            return String.IsNullOrEmpty(value) ? "" : Convert.ToBase64String(ProtectedData.Protect(
                Encoding.UTF8.GetBytes(value), null, DataProtectionScope.CurrentUser));
        }
        public string Credential()
        {
            return String.IsNullOrEmpty(Secret) ? "" : Encoding.UTF8.GetString(ProtectedData.Unprotect(
                Convert.FromBase64String(Secret), null, DataProtectionScope.CurrentUser));
        }
    }

    public class Settings
    {
        public string Distro { get; set; }
        public bool SshSetup { get; set; }
        public string User { get; set; }
        public string Bridge { get; set; }
        public string Companion { get; set; }
        public string Installer { get; set; }
        public string Font { get; set; }
        public int FontSize { get; set; }
        public string LastSession { get; set; }
        public double Width { get; set; }
        public double Height { get; set; }
        public double SidebarWidth { get; set; }
        public bool SidebarHidden { get; set; }
        public bool Maximized { get; set; }
        public List<HostProfile> Hosts { get; set; }
        public string LastHost { get; set; }
    }

    public class Session : INotifyPropertyChanged
    {
        string title, cwd, device, shortcut;
        int clients;
        bool current, pinned;
        public event PropertyChangedEventHandler PropertyChanged;
        void Set<T>(ref T field, T value)
        {
            if (EqualityComparer<T>.Default.Equals(field, value)) return;
            field = value;
            if (PropertyChanged != null) PropertyChanged(this, new PropertyChangedEventArgs(null));
        }
        public string Name { get; set; }
        public string Title { get { return title; } set { Set(ref title, value); } }
        public string Cwd { get { return cwd; } set { Set(ref cwd, value); } }
        public string Device { get { return device; } set { Set(ref device, value); } }
        public int Clients { get { return clients; } set { Set(ref clients, value); } }
        public bool Current { get { return current; } set { Set(ref current, value); } }
        public string Shortcut { get { return shortcut; } set { Set(ref shortcut, value); } }
        public bool Pinned { get { return pinned; } set { Set(ref pinned, value); } }
        public string Home { get; set; }
        public bool HasTitle { get { return !String.IsNullOrWhiteSpace(Title) && Title != Name && Title != Cwd; } }
        public string PathLabel
        {
            get {
                if (String.IsNullOrEmpty(Cwd)) return "Shell";
                if (Cwd == Home) return "~  主目录";
                string path = !String.IsNullOrEmpty(Home) && Cwd.StartsWith(Home + "/", StringComparison.Ordinal) ? "~" + Cwd.Substring(Home.Length) : Cwd;
                int last = path.LastIndexOf('/');
                if (path.Length <= 32 || last < 1) return path;
                int parent = path.LastIndexOf('/', last - 1);
                return "…" + path.Substring(parent >= 0 && path.Length - parent <= 30 ? parent : last);
            }
        }
        public string Summary { get { return (HasTitle ? Title + "   ·   " : "") + (String.IsNullOrEmpty(Cwd) ? "Shell" : Cwd); } }
        public string SearchText { get { return Name + " " + Title + " " + Cwd + " " + PathLabel + " " + Device; } }
        public string Details { get { return Name + (HasTitle ? "\n" + Title : "") + "\n" + Cwd + "\n" + (Clients > 0 || Current ? Status : "可连接"); } }
        public string Status { get { return Current ? "当前" : Clients > 0 ? Device + " 占用" : ""; } }
        public string StatusColor { get { return Current ? "#7BE3C2" : Clients > 0 ? "#F3C583" : "#8FA2BA"; } }
    }

    public sealed class ClipboardContent
    {
        public string Text;
        public string[] Files;
        public BitmapSource Image;
    }

    public static class WindowsClipboard
    {
        [DllImport("user32.dll", SetLastError = true)] static extern bool OpenClipboard(IntPtr owner);
        [DllImport("user32.dll")] static extern bool CloseClipboard();
        [DllImport("user32.dll", SetLastError = true)] static extern bool EmptyClipboard();
        [DllImport("user32.dll")] static extern bool IsClipboardFormatAvailable(uint format);
        [DllImport("user32.dll", SetLastError = true)] static extern IntPtr GetClipboardData(uint format);
        [DllImport("user32.dll", SetLastError = true)] static extern IntPtr SetClipboardData(uint format, IntPtr data);
        [DllImport("kernel32.dll", SetLastError = true)] static extern IntPtr GlobalAlloc(uint flags, UIntPtr size);
        [DllImport("kernel32.dll", SetLastError = true)] static extern IntPtr GlobalLock(IntPtr memory);
        [DllImport("kernel32.dll")] static extern bool GlobalUnlock(IntPtr memory);
        [DllImport("kernel32.dll")] static extern IntPtr GlobalFree(IntPtr memory);
        [DllImport("shell32.dll", EntryPoint = "DragQueryFileW", CharSet = CharSet.Unicode)]
        static extern uint DragQueryFile(IntPtr drop, uint index, StringBuilder path, uint length);

        static void Check(bool success)
        {
            if (!success) throw new ExternalException("Windows 剪贴板暂时无法访问。", Marshal.GetHRForLastWin32Error());
        }

        public static ClipboardContent Read(IntPtr owner)
        {
            Check(OpenClipboard(owner));
            try {
                var content = new ClipboardContent();
                if (IsClipboardFormatAvailable(15)) {
                    IntPtr drop = GetClipboardData(15); Check(drop != IntPtr.Zero);
                    uint count = DragQueryFile(drop, UInt32.MaxValue, null, 0);
                    var paths = new List<string>();
                    for (uint index = 0; index < count; index++) {
                        uint length = DragQueryFile(drop, index, null, 0);
                        var path = new StringBuilder(checked((int)length + 1));
                        DragQueryFile(drop, index, path, length + 1); paths.Add(path.ToString());
                    }
                    content.Files = paths.ToArray();
                } else if (IsClipboardFormatAvailable(2)) {
                    // Windows synthesizes CF_BITMAP from CF_DIB/CF_DIBV5.
                    // Copy its pixels while the clipboard is open: a frozen
                    // InteropBitmap may still refer to the owner's GDI handle.
                    IntPtr bitmap = GetClipboardData(2); Check(bitmap != IntPtr.Zero);
                    var source = Imaging.CreateBitmapSourceFromHBitmap(bitmap, IntPtr.Zero, Int32Rect.Empty,
                        BitmapSizeOptions.FromEmptyOptions());
                    int stride = checked((source.PixelWidth * source.Format.BitsPerPixel + 7) / 8);
                    var pixels = new byte[checked(stride * source.PixelHeight)];
                    source.CopyPixels(pixels, stride, 0);
                    content.Image = BitmapSource.Create(source.PixelWidth, source.PixelHeight, source.DpiX, source.DpiY,
                        source.Format, source.Palette, pixels, stride);
                    content.Image.Freeze();
                } else if (IsClipboardFormatAvailable(13)) {
                    IntPtr memory = GetClipboardData(13); Check(memory != IntPtr.Zero);
                    IntPtr pointer = GlobalLock(memory); Check(pointer != IntPtr.Zero);
                    try { content.Text = Marshal.PtrToStringUni(pointer) ?? ""; }
                    finally { GlobalUnlock(memory); }
                }
                return content;
            } finally { CloseClipboard(); }
        }

        public static void SetText(IntPtr owner, string text)
        {
            var bytes = Encoding.Unicode.GetBytes(text + "\0");
            IntPtr memory = GlobalAlloc(0x42, new UIntPtr((uint)bytes.Length)); Check(memory != IntPtr.Zero);
            try {
                IntPtr pointer = GlobalLock(memory); Check(pointer != IntPtr.Zero);
                try { Marshal.Copy(bytes, 0, pointer, bytes.Length); }
                finally { GlobalUnlock(memory); }
                Check(OpenClipboard(owner));
                try {
                    Check(EmptyClipboard());
                    Check(SetClipboardData(13, memory) != IntPtr.Zero);
                    memory = IntPtr.Zero; // The clipboard now owns this allocation.
                } finally { CloseClipboard(); }
            } finally { if (memory != IntPtr.Zero) GlobalFree(memory); }
        }
    }

    public sealed class SidebarScroll : IDisposable
    {
        readonly ListBox list;
        readonly Stopwatch elapsed = new Stopwatch();
        ScrollViewer viewer;
        double start, target;
        bool animating;
        public SidebarScroll(ListBox list)
        {
            this.list = list;
            list.Loaded += (s, e) => viewer = FindChild<ScrollViewer>(list);
            list.PreviewMouseWheel += Wheel;
            list.PreviewMouseDown += (s, e) => Cancel();
            list.PreviewKeyDown += (s, e) => Cancel();
            list.AddHandler(Thumb.DragStartedEvent, new DragStartedEventHandler((s, e) => Cancel()), true);
        }
        public static T FindChild<T>(DependencyObject parent) where T : DependencyObject
        {
            if (parent == null) return null;
            for (int i = 0; i < VisualTreeHelper.GetChildrenCount(parent); i++) {
                var child = VisualTreeHelper.GetChild(parent, i);
                var result = child as T ?? FindChild<T>(child);
                if (result != null) return result;
            }
            return null;
        }
        void Wheel(object sender, MouseWheelEventArgs e)
        {
            if (viewer == null) viewer = FindChild<ScrollViewer>(list);
            if (viewer == null || viewer.ScrollableHeight <= 0) return;
            e.Handled = true;
            double step = SystemParameters.WheelScrollLines < 0 ? viewer.ViewportHeight * .8 :
                          Math.Max(1, SystemParameters.WheelScrollLines) * 16;
            target = Math.Max(0, Math.Min(viewer.ScrollableHeight,
                (animating ? target : viewer.VerticalOffset) - e.Delta / 120.0 * step));
            start = viewer.VerticalOffset;
            elapsed.Restart();
            if (!animating) { animating = true; CompositionTarget.Rendering += Frame; }
        }
        void Frame(object sender, EventArgs e)
        {
            double progress = Math.Min(1, elapsed.Elapsed.TotalMilliseconds / 140);
            double eased = 1 - Math.Pow(1 - progress, 3);
            viewer.ScrollToVerticalOffset(start + (target - start) * eased);
            if (progress >= 1) Cancel();
        }
        public void Cancel()
        {
            if (animating) { CompositionTarget.Rendering -= Frame; animating = false; }
        }
        public void Reset()
        {
            Cancel();
            if (viewer != null) viewer.ScrollToVerticalOffset(0);
        }
        public void Dispose() { Cancel(); }
    }

    public class BridgeClient : IDisposable
    {
        readonly Process process;
        readonly StreamWriter commandInput;
        readonly Task<string> standardError;
        readonly object writeLock = new object();
        readonly BlockingCollection<string> commands = new BlockingCollection<string>();
        volatile bool disposed;
        int failed;
        public PortForwards Forwards { get; set; }
        public event Action<Dictionary<string, object>> Message;
        public event Action<string> Failed;

        // Quote for Windows CreateProcess, not for any shell. All paths/names
        // after --exec are literal arguments; no bash -c or command substitution.
        public static string Quote(string value)
        {
            // wsl.exe parses its option prefix before normal argv unquoting.
            if (value.Length > 0 && !value.Any(c => Char.IsWhiteSpace(c) || c == '"')) return value;
            var quoted = new StringBuilder("\"");
            int slashes = 0;
            foreach (char character in value) {
                if (character == '\\') { slashes++; continue; }
                quoted.Append('\\', character == '"' ? slashes * 2 + 1 : slashes);
                quoted.Append(character); slashes = 0;
            }
            quoted.Append('\\', slashes * 2); quoted.Append('"');
            return quoted.ToString();
        }

        public BridgeClient(Settings settings, string isolatedHome, HostProfile host = null)
        {
            string credential = host != null && !host.Local ? host.Credential() : null;
            var arguments = new List<string> { "--distribution", settings.Distro };
            if (!String.IsNullOrEmpty(settings.User)) arguments.AddRange(new[] { "--user", settings.User });
            arguments.Add("--exec");
            if (!String.IsNullOrEmpty(isolatedHome)) { arguments.Add("env"); arguments.Add("HOME=" + isolatedHome); }
            if (host != null && !host.Local)
                arguments.AddRange(new[] { "python3", "-u", Path.GetDirectoryName(settings.Bridge).Replace('\\', '/') + "/ssh_bridge.py",
                    settings.Companion, settings.Installer ?? Path.GetDirectoryName(settings.Bridge).Replace('\\', '/') + "/install.sh" });
            else arguments.AddRange(new[] { "python3", "-u", settings.Bridge, "--companion", settings.Companion });
            process = new Process();
            process.StartInfo = new ProcessStartInfo {
                FileName = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.System), "wsl.exe"),
                WorkingDirectory = Environment.GetFolderPath(Environment.SpecialFolder.UserProfile),
                Arguments = String.Join(" ", arguments.Select(Quote)),
                UseShellExecute = false, CreateNoWindow = true,
                RedirectStandardInput = true, RedirectStandardOutput = true, RedirectStandardError = true,
                StandardOutputEncoding = new UTF8Encoding(false), StandardErrorEncoding = new UTF8Encoding(false)
            };
            process.Start();
            commandInput = new StreamWriter(process.StandardInput.BaseStream, new UTF8Encoding(false)) { AutoFlush = true };
            standardError = process.StandardError.ReadToEndAsync();
            Task.Run(() => {
                try { foreach (var command in commands.GetConsumingEnumerable()) commandInput.WriteLine(command); }
                catch (Exception error) { ReportFailure(error.Message); }
                finally { try { commandInput.Close(); } catch (IOException) { } }
            });
            if (host != null && !host.Local) Send(new { action = "connect", host = new {
                host.Address, host.Port, host.Username, host.PrivateKey, host.PlainSsh, Credential = credential } });
        }

        void ReportFailure(string message)
        {
            if (!disposed && Interlocked.Exchange(ref failed, 1) == 0 && Failed != null) Failed(message);
        }

        public void StartReading()
        {
            Task.Run(() => {
                try {
                    var readerJson = new JavaScriptSerializer { MaxJsonLength = 4 * 1024 * 1024 };
                    string line, lastError = null;
                    while ((line = process.StandardOutput.ReadLine()) != null) {
                        var message = readerJson.Deserialize<Dictionary<string, object>>(line);
                        if (Convert.ToString(message["type"]) == "error" && (!message.ContainsKey("id") || message["id"] == null))
                            lastError = Convert.ToString(message["message"]);
                        var forwards = Forwards;
                        if (forwards != null && forwards.Handle(message)) continue;
                        var callback = Message;
                        if (callback != null) callback(message);
                    }
                    if (!disposed) {
                        var detail = standardError.GetAwaiter().GetResult().Trim();
                        ReportFailure(lastError ?? (String.IsNullOrEmpty(detail) ? "主机连接已关闭。点击重新连接主机后继续工作。" : detail));
                    }
                } catch (Exception error) {
                    ReportFailure(error.Message);
                }
            });
        }

        public void Send(object value)
        {
            if (disposed) return;
            // Do not hold the command lock while a worker serializes an image;
            // input and resize events still enqueue on the window thread.
            string command = new JavaScriptSerializer { MaxJsonLength = 24 * 1024 * 1024 }.Serialize(value);
            lock (writeLock) {
                if (disposed) return;
                commands.Add(command);
            }
        }

        public void Dispose()
        {
            if (disposed) return;
            if (Forwards != null) Forwards.Dispose();
            lock (writeLock) {
                if (disposed) return;
                disposed = true;
                string ignored;
                while (commands.TryTake(out ignored)) { }
                commands.Add("{\"action\":\"shutdown\"}");
                commands.CompleteAdding();
            }
            // The bridge handles EOF and drains the supervisor before exiting.
            Task.Run(() => {
                try { if (!process.WaitForExit(7000)) process.Kill(); }
                catch (InvalidOperationException) { }
                finally { process.Dispose(); }
            });
        }
    }

    public class NativeConnection : ITerminalConnection
    {
        readonly BridgeClient bridge;
        readonly int generation;
        readonly Decoder decoder = Encoding.UTF8.GetDecoder();
        readonly object inputLock = new object();
        string inputTail = "";
        string modeTail = "";
        bool bracketedPaste;
        public bool MouseTracking { get; private set; }
        public event EventHandler<TerminalOutputEventArgs> TerminalOutput;
        public Action<uint, uint> SizeChanged;
        public bool Connected;

        public NativeConnection(BridgeClient bridge, int generation)
        { this.bridge = bridge; this.generation = generation; }
        public void Start() { }
        public void WriteInput(string data)
        {
            if (!Connected || String.IsNullOrEmpty(data)) return;
            lock (inputLock) {
                data = inputTail + data; inputTail = "";
                // WM_CHAR delivers supplementary characters in two UTF-16
                // messages. Keep a trailing high surrogate until its pair
                // arrives instead of encoding each half as a replacement.
                if (Char.IsHighSurrogate(data[data.Length - 1])) {
                    inputTail = data.Substring(data.Length - 1);
                    data = data.Substring(0, data.Length - 1);
                }
                var bytes = Encoding.UTF8.GetBytes(data);
                for (int offset = 0; offset < bytes.Length; offset += 16384)
                    bridge.Send(new { action = "input", generation = generation,
                        data = Convert.ToBase64String(bytes, offset, Math.Min(16384, bytes.Length - offset)) });
            }
        }
        public void Resize(uint rows, uint columns)
        {
            if (rows < 2 || columns < 10) return;
            bridge.Send(new { action = "resize", rows = rows, columns = columns });
            if (SizeChanged != null) SizeChanged(rows, columns);
        }
        public void Close() { Connected = false; }
        public void Paste(string text)
        {
            text = new string(text.Where(c => c == '\n' || c == '\t' || !Char.IsControl(c)).ToArray());
            WriteInput(bracketedPaste ? "\x1b[200~" + text + "\x1b[201~" : text);
        }
        public void Receive(string value)
        {
            var bytes = Convert.FromBase64String(value);
            var chars = new char[Encoding.UTF8.GetMaxCharCount(bytes.Length)];
            int count = decoder.GetChars(bytes, 0, bytes.Length, chars, 0);
            string text = new string(chars, 0, count);
            string modes = modeTail + text;
            foreach (System.Text.RegularExpressions.Match match in System.Text.RegularExpressions.Regex.Matches(
                modes, "\x1b\\[\\?([0-9;]+)([hl])|\u001bc")) {
                if (match.Value == "\u001bc") { bracketedPaste = false; MouseTracking = false; }
                else foreach (string mode in match.Groups[1].Value.Split(';')) {
                    bool enabled = match.Groups[2].Value == "h";
                    if (mode == "2004") bracketedPaste = enabled;
                    if (mode == "1000" || mode == "1002" || mode == "1003") {
                        // Native TerminalInput makes these modes exclusive;
                        // even resetting one disables the current mode.
                        MouseTracking = enabled;
                    }
                }
            }
            modeTail = modes.Substring(Math.Max(0, modes.Length - 32));
            var callback = TerminalOutput;
            if (callback != null && count > 0) callback(this, new TerminalOutputEventArgs(text));
        }
    }

    public partial class DesktopController
    {
        public Window Window { get; private set; }
        public TerminalControl Terminal { get; private set; }
        public BridgeClient Bridge { get; private set; }
        public NativeConnection Connection { get; private set; }
        public List<Session> Sessions { get; private set; }
        public string ActiveName { get; private set; }
        public bool IsConnected { get { return Connection != null && Connection.Connected; } }
        public bool Ready { get; private set; }
        public bool Plain { get; private set; }
        public Func<string, string, bool> Confirm;
        readonly Settings settings;
        readonly string settingsPath;
        readonly string isolatedHome;
        readonly DispatcherTimer refreshTimer;
        readonly TextBox search;
        readonly ListBox sessionList;
        readonly ObservableCollection<Session> visibleSessions = new ObservableCollection<Session>();
        readonly SidebarScroll sidebarScroll;
        readonly object messageLock = new object();
        readonly Queue<KeyValuePair<BridgeClient, Dictionary<string, object>>> messages = new Queue<KeyValuePair<BridgeClient, Dictionary<string, object>>>();
        bool drainScheduled;
        int generation, nextGeneration, pendingGeneration;
        bool closing, fetching, switching, maximizeOnActivation;
        string home = "~", lastError, pendingName;
        Action<bool, string> attachCompleted;
        HwndSource hwndSource;
        TerminalContainer mouseHost;
        int copiedKey;
        int zoomWheelDelta;
        string clipboardRequest;
        sealed class HostLink
        {
            public BridgeClient Client;
            public Dictionary<string, object> ReadyInfo;
            public string Error;
        }
        readonly Dictionary<string, HostLink> hostLinks = new Dictionary<string, HostLink>();
        readonly ComboBox hostPicker;
        bool updatingHosts;
        public HostProfile SelectedHost { get; private set; }
        public IList<HostProfile> Hosts { get { return settings.Hosts.AsReadOnly(); } }

        T Control<T>(string name) where T : class { return (T)Window.FindName(name); }
        void Text(string name, string value) { Control<TextBlock>(name).Text = value; }
        void Enable(string name, bool value) { Control<Button>(name).IsEnabled = value; }
        void Click(string name, RoutedEventHandler handler) { Control<Button>(name).Click += handler; }

        public DesktopController(string configuration, string isolatedHome = null)
        {
            settingsPath = configuration;
            this.isolatedHome = isolatedHome;
            settings = new JavaScriptSerializer().Deserialize<Settings>(File.ReadAllText(configuration));
            if (settings.Hosts == null || settings.Hosts.Count == 0) settings.Hosts = new List<HostProfile> {
                new HostProfile { Id = "local-wsl", Label = "本机 WSL · " + settings.Distro, Local = true,
                    Port = 22, LastSession = settings.LastSession } };
            SelectedHost = settings.Hosts.FirstOrDefault(item => item.Id == settings.LastHost) ?? settings.Hosts[0];
            using (var reader = File.OpenRead(Path.Combine(AppDomain.CurrentDomain.BaseDirectory, "MainWindow.xaml")))
                Window = (Window)XamlReader.Load(reader);
            var icon = Path.Combine(AppDomain.CurrentDomain.BaseDirectory, "icon.ico");
            if (File.Exists(icon)) Window.Icon = System.Windows.Media.Imaging.BitmapFrame.Create(new Uri(icon));
            Terminal = Control<TerminalControl>("Terminal");
            search = Control<TextBox>("SearchBox");
            WireTextClipboard(search);
            sessionList = Control<ListBox>("SessionList");
            sessionList.ItemsSource = visibleSessions;
            sidebarScroll = new SidebarScroll(sessionList);
            Sessions = new List<Session>();
            hostPicker = Control<ComboBox>("HostPicker");
            hostPicker.ItemsSource = settings.Hosts;
            hostPicker.SelectedItem = SelectedHost;
            hostPicker.SelectionChanged += (s, e) => {
                if (updatingHosts) return;
                var host = hostPicker.SelectedItem as HostProfile;
                if (host != null && host != SelectedHost) SelectHost(host.Id);
            };
            InitializeWorkspace();
            Click("AddHostButton", (s, e) => HostDialog(null));
            Click("EditHostButton", (s, e) => HostDialog(SelectedHost));
            Click("ForwardButton", (s, e) => ForwardDialog());
            Confirm = ConfirmationDialog;
            search.TextChanged += (s, e) => {
                sidebarScroll.Reset();
                if (search.Text.Length == 0 && ActiveName != null) revealActive = true;
                RenderList();
            };
            // Button.Click represents a completed click on this row. Selection,
            // scrollbar mouse-up and arrow-key browsing never open a terminal.
            sessionList.AddHandler(Button.ClickEvent, new RoutedEventHandler((s, e) => {
                var button = e.OriginalSource as Button;
                var session = button == null ? null : button.DataContext as Session;
                if (session == null) return;
                e.Handled = true;
                if (Equals(button.Tag, "Pin")) { TogglePin(session); return; }
                sessionList.SelectedItem = session;
                Open(session);
            }));
            Click("NewButton", (s, e) => NewDialog());
            Click("RefreshButton", (s, e) => { Refresh(); FocusTerminal(); });
            Click("DetachButton", (s, e) => Detach());
            Click("CopyButton", (s, e) => Copy());
            Click("PasteButton", (s, e) => Paste());
            Click("ReconnectButton", (s, e) => {
                if (!Ready) { StartBridge(); return; }
                var selected = Sessions.FirstOrDefault(item => item.Name == ActiveName);
                if (selected != null) Open(selected); else Refresh();
            });
            Window.SourceInitialized += (s, e) => {
                hwndSource = HwndSource.FromHwnd(new WindowInteropHelper(Window).Handle);
                RestoreWindowBounds();
                ComponentDispatcher.ThreadFilterMessage += ThreadMessage;
                Native.DarkTitle(new WindowInteropHelper(Window).Handle);
            };
            Window.PreviewKeyDown += (s, e) => { if (Shortcut(e.Key, Keyboard.Modifiers)) e.Handled = true; };
            Window.Loaded += (s, e) => {
                Theme();
                if (settings.SshSetup && SelectedHost.Local && settings.Hosts.All(h => h.Local)) {
                    waitingForHost = true;
                    Welcome("准备好主机地址、用户名和密码或私钥。连接前请核对主机指纹。");
                    Text("StatusLabel", "等待添加 SSH 主机");
                    Window.Dispatcher.BeginInvoke(new Action(() => { if (!closing) HostDialog(null); }));
                } else StartBridge();
            };
            Terminal.SizeChanged += (s, e) => Resize();
            Terminal.Loaded += (s, e) => HookTerminalMouse();
            // The WPF scrollbar has a separate wheel route from the native HWND.
            Terminal.PreviewMouseWheel += (s, e) => {
                e.Handled = ZoomWheel(e.Delta, (Keyboard.Modifiers & ModifierKeys.Control) != 0);
            };
            Window.Closing += (s, e) => {
                if (!CanLeavePlain()) { e.Cancel = true; return; }
                closing = true;
                lock (messageLock) { messages.Clear(); Monitor.PulseAll(messageLock); }
                refreshTimer.Stop();
                sidebarScroll.Dispose();
                ComponentDispatcher.ThreadFilterMessage -= ThreadMessage;
                if (mouseHost != null) mouseHost.MessageHook -= TerminalMouse;
                foreach (var link in hostLinks.Values) link.Client.Dispose();
                if (isolatedHome == null) {
                    try { SaveSettings(); }
                    catch (IOException) { }
                    catch (UnauthorizedAccessException) { }
                }
            };
            refreshTimer = new DispatcherTimer { Interval = TimeSpan.FromSeconds(3) };
            refreshTimer.Tick += (s, e) => Refresh();
        }

        void RestoreWindowBounds()
        {
            // Saved WPF sizes are in DIPs; monitor bounds are physical pixels.
            // CenterScreen can place an oversized window's caption above the
            // display, so constrain the size before choosing its position.
            var work = Native.WorkArea(hwndSource.Handle);
            var bounds = new MatrixTransform(hwndSource.CompositionTarget.TransformFromDevice).TransformBounds(work);
            double availableWidth = Math.Max(1, bounds.Width - 48);
            double availableHeight = Math.Max(1, bounds.Height - 48);
            double width = settings.Width >= Window.MinWidth && !Double.IsInfinity(settings.Width) ? settings.Width : Window.Width;
            double height = settings.Height >= Window.MinHeight && !Double.IsInfinity(settings.Height) ? settings.Height : Window.Height;
            Window.MinWidth = Math.Min(Window.MinWidth, availableWidth);
            Window.MinHeight = Math.Min(Window.MinHeight, availableHeight);
            Window.Width = Math.Min(width, availableWidth);
            Window.Height = Math.Min(height, availableHeight);
            Window.WindowStartupLocation = WindowStartupLocation.Manual;
            Window.Left = bounds.Left + (bounds.Width - Window.Width) / 2;
            Window.Top = bounds.Top + (bounds.Height - Window.Height) / 2;
            if (!settings.Maximized) return;
            if (Window.ShowActivated) Window.WindowState = WindowState.Maximized;
            else {
                // ShowWindow(SW_SHOWMAXIMIZED) activates even a WPF window
                // created with ShowActivated=false. Keep the restored bounds
                // until the user actually selects the updated application.
                maximizeOnActivation = true;
                Window.Activated += RestoreMaximized;
            }
        }

        void RestoreMaximized(object sender, EventArgs args)
        {
            Window.Activated -= RestoreMaximized;
            maximizeOnActivation = false;
            if (!closing && Window.WindowState == WindowState.Normal) Window.WindowState = WindowState.Maximized;
        }

        static uint ColorRef(string hex)
        {
            var color = (Color)ColorConverter.ConvertFromString(hex);
            return (uint)(color.R | color.G << 8 | color.B << 16);
        }
        void Theme()
        {
            var colors = new[] { "#10141B", "#EB7B85", "#82D9A4", "#EBCB8B", "#82AAFF", "#C792EA", "#79D9DF", "#CDD6E6",
                                 "#627088", "#FF94A0", "#9FE8BC", "#F8DDA2", "#A5C2FF", "#DFB3F3", "#A1EEF0", "#F3F5FA" };
            Terminal.SetTheme(new TerminalTheme {
                DefaultBackground = ColorRef("#10141B"), DefaultForeground = ColorRef("#DDE4F0"),
                DefaultSelectionBackground = ColorRef("#365A59"), CursorStyle = CursorStyle.BlinkingBar,
                ColorTable = colors.Select(ColorRef).ToArray()
            }, String.IsNullOrEmpty(settings.Font) ? "Cascadia Mono" : settings.Font,
                (short)(settings.FontSize >= 8 && settings.FontSize <= 32 ? settings.FontSize : 12),
                (Color)ColorConverter.ConvertFromString("#10141B"));
        }

        bool ZoomWheel(int delta, bool control)
        {
            if (!control || !IsConnected) { zoomWheelDelta = 0; return false; }
            // Precision wheels may deliver several messages per notch.
            zoomWheelDelta += delta;
            int steps = zoomWheelDelta / 120;
            zoomWheelDelta %= 120;
            SetFontSize(FontSize + steps, false);
            return true;
        }

        void StartBridge()
        {
            waitingForHost = false;
            Plain = Ready = false; fetching = switching = false;
            HostLink old;
            if (hostLinks.TryGetValue(SelectedHost.Id, out old)) {
                hostLinks.Remove(SelectedHost.Id); Bridge = null; old.Client.Dispose();
            }
            loadingList = connectingHost = true;
            welcomeNote = null; hostDevice = null;
            Text("ForwardCount", "");
            Text("StatusLabel", SelectedHost.DisplayName);
            RenderWorkspace(); RenderList();
            try {
                var host = SelectedHost;
                var client = Bridge = new BridgeClient(settings, isolatedHome, host);
                var link = new HostLink { Client = client };
                hostLinks[host.Id] = link;
                client.Message += message => QueueMessage(client, message);
                client.Failed += error => Window.Dispatcher.BeginInvoke(new Action(() => {
                    if (closing) return;
                    if (client.Forwards != null) { client.Forwards.Dispose(); client.Forwards = null; }
                    link.Error = error; link.ReadyInfo = null;
                    if (Bridge == client) Failure(error);
                }));
                Bridge.StartReading();
            } catch (Exception error) { Failure(error.Message); }
        }

        public void SelectHost(string id, bool confirmed = false)
        {
            var host = settings.Hosts.FirstOrDefault(item => item.Id == id);
            if (host == null || host == SelectedHost) return;
            if (switching || (!confirmed && !CanLeavePlain())) { hostPicker.SelectedItem = SelectedHost; return; }
            refreshTimer.Stop();
            if (Bridge != null && Bridge.Forwards != null) { Bridge.Forwards.Dispose(); Bridge.Forwards = null; }
            if (Connection != null) Connection.Close();
            if (Bridge != null && Ready) Bridge.Send(new { action = "detach", id = "detach" });
            SelectedHost = host; settings.LastHost = id; hostPicker.SelectedItem = host;
            // A cached SSH link can deliver the previous detach after a fast round trip.
            // Retire that PTY generation before creating the new host workspace.
            generation = 0; Plain = false;
            Ready = false; fetching = false; ActiveName = null; Connection = null; Bridge = null;
            previousName = lastError = null; revealActive = false;
            Sessions.Clear(); search.Clear(); sidebarScroll.Reset(); RenderList();
            Text("SizeLabel", "");
            Welcome(null);
            HostLink link;
            if (hostLinks.TryGetValue(id, out link) && link.ReadyInfo != null) {
                Bridge = link.Client;
                Receive(link.ReadyInfo);
            } else StartBridge();
            PersistProfiles();
        }

        void QueueMessage(BridgeClient client, Dictionary<string, object> message)
        {
            lock (messageLock) {
                // Bound pending output rather than let a busy program allocate
                // an unlimited UI queue. Leave layout and input priority intact.
                while (!closing && messages.Count >= 64) Monitor.Wait(messageLock, 100);
                if (closing) return;
                messages.Enqueue(new KeyValuePair<BridgeClient, Dictionary<string, object>>(client, message));
                if (drainScheduled) return;
                drainScheduled = true;
                Window.Dispatcher.BeginInvoke(DispatcherPriority.Background, new Action(DrainMessages));
            }
        }

        void DrainMessages()
        {
            var elapsed = Stopwatch.StartNew();
            do {
                KeyValuePair<BridgeClient, Dictionary<string, object>> item;
                lock (messageLock) {
                    if (messages.Count == 0 || closing) { drainScheduled = false; Monitor.PulseAll(messageLock); return; }
                    item = messages.Dequeue(); Monitor.PulseAll(messageLock);
                }
                var link = hostLinks.Values.FirstOrDefault(value => value.Client == item.Key);
                if (link == null) continue;
                string kind = StringValue(item.Value, "type");
                if (kind == "ready") { link.ReadyInfo = item.Value; link.Error = null; }
                if (kind == "error" && String.IsNullOrEmpty(StringValue(item.Value, "id"))) {
                    link.ReadyInfo = null; link.Error = StringValue(item.Value, "message");
                }
                if (item.Key == Bridge) Receive(item.Value);
                else if (kind == "host_check") item.Key.Send(new { action = "host_setup", mode = "cancel" });
                else if (kind == "ssh_host_key") item.Key.Send(new { action = "ssh_reply", accept = false });
            } while (elapsed.ElapsedMilliseconds < 6);
            Window.Dispatcher.BeginInvoke(DispatcherPriority.Background, new Action(DrainMessages));
        }

        public void Refresh()
        {
            if (!Ready || fetching) return;
            fetching = true;
            Bridge.Send(new { action = "list", id = "list" });
        }

        public void Open(Session session)
        {
            if (session == null || !Sessions.Contains(session)) return;
            if (IsConnected && session.Name == ActiveName) {
                search.Clear(); FocusTerminal(); return;
            }
            Attach(session.Name, true, null);
        }

        public void Attach(string name, bool existing, string cwd)
        {
            if (!Ready || switching || (IsConnected && ActiveName == name)) return;
            switching = true;
            pendingName = name; pendingGeneration = ++nextGeneration;
            RenderWorkspace();
            Text("StatusLabel", "正在连接 " + name + "…");
            Bridge.Send(new { action = "attach", id = "attach", generation = pendingGeneration, name = name,
                existing = existing, cwd = cwd ?? home });
        }

        void Connecting(string name, int newGeneration)
        {
            clipboardRequest = null; copiedKey = 0;
            lastError = null;
            if (!String.IsNullOrEmpty(ActiveName) && ActiveName != name) previousName = ActiveName;
            ActiveName = name; if (!Plain) SelectedHost.LastSession = name; generation = newGeneration;
            revealActive = true;
            search.Clear();
            if (Connection != null) Connection.Close();
            Connection = new NativeConnection(Bridge, generation);
            Connection.SizeChanged = (rows, columns) => Text("SizeLabel", columns + " × " + rows);
            Terminal.Visibility = Visibility.Visible;
            Show("StartPage", false);
            Terminal.UpdateLayout();
            Terminal.Connection = Connection;
            HookTerminalMouse();
            // Use an unambiguous RIS byte pair: this pinned WPF adapter's own
            // reset literal can consume the 'c' as part of its hex escape.
            Connection.Receive(Convert.ToBase64String(Encoding.UTF8.GetBytes("\u001bc")));
            Theme();
            Resize();
            welcomeNote = null;
        }

        void Resize()
        {
            if (Connection == null || Terminal.Visibility != Visibility.Visible) return;
            Terminal.TriggerResize(new Size(Math.Max(10, Terminal.ActualWidth - 10), Math.Max(10, Terminal.ActualHeight)));
        }

        bool CanLeavePlain()
        {
            return !Plain || !IsConnected || Confirm("断开普通 SSH", "这是一条临时连接。断开后无法恢复当前终端，正在运行的程序可能会结束。");
        }

        public void Detach()
        {
            if (Bridge == null || !Ready || switching || !IsConnected || !CanLeavePlain()) return;
            Bridge.Forwards.Pause(true);
            Connection.Close(); Enable("DetachButton", false);
            Bridge.Send(new { action = "detach", id = "detach" });
        }

        void Welcome(string message)
        {
            zoomWheelDelta = 0;
            clipboardRequest = null; copiedKey = 0;
            if (Connection != null) Connection.Close();
            Terminal.Visibility = Visibility.Collapsed;
            welcomeNote = message;
            Enable("PasteButton", false); Enable("CopyButton", false);
            RenderWorkspace(); RenderList();
        }

        void CompletePending(bool success, string message)
        {
            switching = false; pendingName = null; pendingGeneration = 0;
            RenderWorkspace();
            var completed = attachCompleted; attachCompleted = null;
            if (completed != null) completed(success, message);
        }

        void Failure(string message)
        {
            Ready = connectingHost = loadingList = fetching = false;
            refreshTimer.Stop();
            if (Bridge != null && Bridge.Forwards != null) { Bridge.Forwards.Dispose(); Bridge.Forwards = null; }
            Sessions.Clear(); Text("ForwardCount", "");
            CompletePending(false, message);
            Text("StatusLabel", SelectedHost.DisplayName);
            Welcome(message);
        }

        static string StringValue(Dictionary<string, object> message, string key)
        { object value; return message.TryGetValue(key, out value) && value != null ? Convert.ToString(value) : ""; }
        static int IntegerValue(Dictionary<string, object> message, string key)
        { object value; return message.TryGetValue(key, out value) && value != null ? Convert.ToInt32(value) : 0; }

        void Receive(Dictionary<string, object> message)
        {
            var kind = StringValue(message, "type");
            if (kind == "ssh_host_key") {
                bool accepted = Confirm("验证 SSH 主机", "首次连接此设备，请核对主机指纹：\n\n" + StringValue(message, "message"));
                Bridge.Send(new { action = "ssh_reply", accept = accepted });
                Text("StatusLabel", accepted ? "正在验证登录并准备主机终端…" : "已取消连接。");
                return;
            }
            if (kind == "host_check") {
                var source = Bridge;
                string mode = CheckHost(message);
                if (source != Bridge || !connectingHost) return;
                source.Send(new { action = "host_setup", mode = mode });
                Text("StatusLabel", mode == "install" ? "正在准备持久终端…" : mode == "plain" ? "正在打开普通 SSH…" : "已取消连接");
                return;
            }
            if (kind == "ready") {
                Plain = StringValue(message, "plain") == "True";
                Ready = loadingList = true; connectingHost = false;
                home = StringValue(message, "home"); hostDevice = StringValue(message, "device");
                SetupForwards();
                welcomeNote = null;
                Text("StatusLabel", Plain ? "普通 SSH · 临时会话" : "关闭窗口后，任务继续运行");
                RenderWorkspace(); RenderList();
                Refresh(); refreshTimer.Start(); return;
            }
            if (kind == "sessions") {
                if (!Ready) return;
                fetching = false;
                var items = (System.Collections.IEnumerable)message["sessions"];
                var existing = Sessions.ToDictionary(item => item.Name);
                var updated = new List<Session>();
                foreach (Dictionary<string, object> item in items) {
                    string name = StringValue(item, "name");
                    Session session;
                    if (!existing.TryGetValue(name, out session)) session = new Session { Name = name, Home = home };
                    session.Title = StringValue(item, "title"); session.Cwd = StringValue(item, "cwd");
                    session.Device = StringValue(item, "device"); session.Clients = IntegerValue(item, "clients");
                    updated.Add(session);
                }
                Sessions = updated;
                // Restore an existing selection once per connection. A missing
                // terminal must never turn into an implicit new session.
                if (loadingList) {
                    loadingList = false;
                    if (Plain && Sessions.Count > 0) {
                        ActiveName = Sessions[0].Name;
                        Attach(ActiveName, true, null);
                    } else if (ActiveName == null && Sessions.Any(item => item.Name == SelectedHost.LastSession)) {
                        ActiveName = SelectedHost.LastSession;
                        revealActive = true;
                    }
                }
                if (previousName != null && Sessions.All(item => item.Name != previousName)) previousName = null;
                if (!IsConnected && !switching && ActiveName != null && ActiveSession() == null) {
                    welcomeNote = null;
                    Text("StatusLabel", "终端已结束");
                    SelectedHost.LastSession = null;
                    revealActive = false;
                }
                RenderList(); RenderWorkspace();
                return;
            }
            if (kind == "error") {
                var error = StringValue(message, "message");
                var id = StringValue(message, "id");
                if (id.StartsWith("paste-")) {
                    if (id != clipboardRequest || IntegerValue(message, "generation") != generation) return;
                    clipboardRequest = null; Enable("PasteButton", IsConnected);
                }
                if (id == "list" || id == "detach") fetching = false;
                if (id == "attach" && IntegerValue(message, "generation") == pendingGeneration) CompletePending(false, error);
                if (String.IsNullOrEmpty(id)) { Failure(error); return; }
                Text("StatusLabel", error);
                if (id == "list") loadingList = false;
                if (id == "attach") { sessionList.SelectedItem = ActiveSession(); FocusTerminal(); }
                if (!IsConnected) Welcome(error);
                return;
            }
            if (kind == "connecting") return;
            int incomingGeneration = IntegerValue(message, "generation");
            if (kind == "busy" && switching && incomingGeneration == pendingGeneration) {
                var device = StringValue(message, "device");
                var confirmed = Confirm("接管终端", "“" + pendingName + "”正在 " + device + " 上使用。\n\n接管后旧设备会断开，里面的任务继续运行。");
                Bridge.Send(new { action = "reply", generation = incomingGeneration,
                    reply = new { action = confirmed ? "takeover" : "cancel", expected = StringValue(message, "token") } });
                if (IsConnected) Terminal.Focus();
                return;
            }
            if (kind == "disconnected" && switching && incomingGeneration == pendingGeneration) {
                var reason = StringValue(message, "reason");
                var detail = StringValue(message, "message");
                var text = reason == "cancelled" ? "已取消接管。可以选择其他终端。" :
                    String.IsNullOrEmpty(detail) ? "未能进入终端，请刷新后重试。" : detail;
                CompletePending(false, text);
                if (!IsConnected) Welcome(text);
                sessionList.SelectedItem = ActiveSession();
                Text("StatusLabel", text); RenderList(); Refresh(); FocusTerminal(); return;
            }
            if (kind == "attached" && switching && incomingGeneration == pendingGeneration) {
                Connecting(StringValue(message, "name"), incomingGeneration);
                Connection.Connected = true;
                CompletePending(true, "");
            }
            if (IntegerValue(message, "generation") != generation) return;
            if (kind == "clipboard") {
                if (StringValue(message, "id") != clipboardRequest) return;
                clipboardRequest = null; Enable("PasteButton", IsConnected);
                if (IsConnected) {
                    var paths = ((System.Collections.IEnumerable)message["paths"]).Cast<object>().Select(Convert.ToString);
                    // Codex recognizes one image path per paste event. Shells
                    // still receive the same space-separated quoted arguments.
                    foreach (string path in paths) Connection.Paste(ShellQuote(path) + " ");
                    Text("StatusLabel", "已粘贴文件 · 图片可作为附件使用");
                }
                return;
            }
            if (kind == "output") { if (Connection != null && (IsConnected || switching)) Connection.Receive(StringValue(message, "data")); return; }
            if (kind == "attached") {
                Bridge.Forwards.Resume(true);
                Connection.Connected = true;
                Enable("PasteButton", true); Enable("DetachButton", true); Enable("KillButton", !Plain);
                Enable("CopyButton", true); RenderList();
                Text("StatusLabel", "已连接");
                Refresh(); Terminal.Focus(); return;
            }
            if (kind == "taken") {
                lastError = "已被 " + StringValue(message, "device") + " 接管。任务继续运行。";
                Text("StatusLabel", lastError); return;
            }
            if (kind == "disconnected") {
                string reason = StringValue(message, "reason");
                if (reason == "switched") return;
                if (Bridge.Forwards != null) Bridge.Forwards.Pause(true);
                string text = !String.IsNullOrEmpty(lastError) ? lastError : reason == "detached" ?
                    "已断开连接。终端里的任务继续运行，随时可以回来。" : "连接已关闭。可以从左侧选择终端重新进入。";
                if (Plain) text = "临时 SSH 会话已关闭。重新连接将打开新的登录终端。";
                Welcome(text); Text("StatusLabel", "终端连接已断开"); lastError = null;
                Refresh();
            }
        }

        bool Copy(bool selectedOnly = false)
        {
            if (!IsConnected) return false;
            bool selected = false;
            try {
                // This native API clears the selection. Read it once: probing
                // first would turn a copy into paste or remote Ctrl+C.
                var text = Terminal.GetSelectedText();
                selected = !String.IsNullOrEmpty(text);
                if (selected) CopyText(text);
                else if (!selectedOnly) Text("StatusLabel", "请先在终端里拖动鼠标选择要复制的文字。");
            } catch (ExternalException) { Text("StatusLabel", "剪贴板正在使用，请稍后再复制。"); }
            if (selected || !selectedOnly) Terminal.Focus();
            return selected;
        }

        static string ShellQuote(string path) { return "'" + path.Replace("'", "'\\''") + "'"; }

        static async Task<T> ClipboardAccess<T>(Func<T> operation)
        {
            // Clipboard calls stay on the STA window thread. A short lock by
            // another Windows app should not lose the already-read selection.
            for (int attempt = 0; ; attempt++) {
                try { return operation(); }
                catch (ExternalException) {
                    if (attempt == 3) throw;
                }
                await Task.Delay(40 << attempt);
            }
        }

        void WireTextClipboard(TextBox box)
        {
            foreach (var command in new[] { ApplicationCommands.Copy, ApplicationCommands.Cut, ApplicationCommands.Paste }) {
                box.CommandBindings.Add(new CommandBinding(command, async (sender, e) => {
                    e.Handled = true;
                    var owner = new WindowInteropHelper(System.Windows.Window.GetWindow(box)).Handle;
                    try {
                        if (e.Command == ApplicationCommands.Paste) {
                            var data = await ClipboardAccess(() => WindowsClipboard.Read(owner));
                            if (data.Text != null && !box.IsReadOnly) {
                                int start = box.SelectionStart;
                                box.SelectedText = data.Text;
                                box.Select(start + data.Text.Length, 0);
                            }
                        } else {
                            string text = box.SelectedText;
                            int start = box.SelectionStart;
                            await ClipboardAccess(() => { WindowsClipboard.SetText(owner, text); return true; });
                            if (e.Command == ApplicationCommands.Cut && !box.IsReadOnly &&
                                box.SelectionStart == start && box.SelectedText == text) box.SelectedText = "";
                        }
                    } catch (ExternalException) {
                        if (!closing) Text("StatusLabel", "剪贴板正在使用，请稍后再试。");
                    }
                }, (sender, e) => {
                    e.Handled = true;
                    e.CanExecute = e.Command == ApplicationCommands.Paste ? !box.IsReadOnly :
                        box.SelectionLength > 0 && (e.Command != ApplicationCommands.Cut || !box.IsReadOnly);
                }));
            }
        }

        async void CopyText(string text, string notice = "已复制选中文字")
        {
            var targetConnection = Connection;
            try {
                await ClipboardAccess(() => { WindowsClipboard.SetText(new WindowInteropHelper(Window).Handle, text); return true; });
                if (!closing && Connection == targetConnection) Text("StatusLabel", notice);
            } catch (ExternalException) {
                if (!closing && Connection == targetConnection) Text("StatusLabel", "剪贴板正在使用，请稍后再复制。");
            }
        }

        async void Paste()
        {
            if (!IsConnected || clipboardRequest != null) return;
            var targetBridge = Bridge;
            var targetConnection = Connection;
            int targetGeneration = generation;
            string request = "paste-" + Guid.NewGuid().ToString("N");
            clipboardRequest = request; Enable("PasteButton", false);
            bool pendingBridge = false;
            try {
                var data = await ClipboardAccess(() => WindowsClipboard.Read(new WindowInteropHelper(Window).Handle));
                if (closing || Connection != targetConnection || !IsConnected) return;
                if (data == null) { Text("StatusLabel", "剪贴板为空。"); return; }
                if (data.Files != null) {
                    var files = data.Files;
                    if (files == null || files.Length == 0) { Text("StatusLabel", "剪贴板里没有可粘贴的文件。"); return; }
                    Text("StatusLabel", "正在读取剪贴板文件…");
                    targetBridge.Send(new { action = "clipboard_files", id = request, generation = targetGeneration, paths = files });
                    pendingBridge = true;
                } else if (data.Image != null) {
                    var image = data.Image;
                    if (image == null) { Text("StatusLabel", "无法读取剪贴板图片，请重新复制图片。"); return; }
                    image = image.Clone(); image.Freeze();
                    Text("StatusLabel", "正在粘贴图片…");
                    Terminal.Focus();
                    await Task.Run(() => {
                        var encoder = new PngBitmapEncoder();
                        encoder.Frames.Add(BitmapFrame.Create(image));
                        using (var stream = new MemoryStream()) {
                            encoder.Save(stream);
                            if (stream.Length > 16 * 1024 * 1024)
                                throw new InvalidOperationException("图片超过 16 MB，请复制图片文件后再粘贴。");
                            targetBridge.Send(new { action = "clipboard_image", id = request, generation = targetGeneration,
                                data = Convert.ToBase64String(stream.ToArray()) });
                        }
                    });
                    pendingBridge = true;
                } else if (data.Text != null) {
                    var text = data.Text;
                    targetConnection.Paste(text.Replace("\r\n", "\n").Replace("\r", "\n"));
                    Text("StatusLabel", "已粘贴文字");
                } else Text("StatusLabel", "剪贴板里没有文字、图片或文件。");
            } catch (ExternalException) {
                if (!closing && Connection == targetConnection && clipboardRequest == request) {
                    Text("StatusLabel", "剪贴板正在使用，请稍后再粘贴。");
                }
            } catch (Exception error) {
                if (!closing && Connection == targetConnection && clipboardRequest == request) {
                    Text("StatusLabel", "粘贴失败：" + error.Message);
                }
            } finally {
                if (!pendingBridge && clipboardRequest == request) {
                    clipboardRequest = null;
                    if (!closing) Enable("PasteButton", IsConnected);
                }
            }
            if (!closing && Connection == targetConnection && IsConnected) Terminal.Focus();
        }

        void HookTerminalMouse()
        {
            var host = SidebarScroll.FindChild<TerminalContainer>(Terminal);
            if (host == mouseHost) return;
            if (mouseHost != null) mouseHost.MessageHook -= TerminalMouse;
            mouseHost = host;
            if (mouseHost != null) mouseHost.MessageHook += TerminalMouse;
        }

        IntPtr TerminalMouse(IntPtr hwnd, int message, IntPtr wParam, IntPtr lParam, ref bool handled)
        {
            // Preserve mouse reports in vim/tmux. Shift selects local terminal
            // operations, as it does in the native Windows Terminal control.
            if (!handled && !closing && message == 0x204 && IsConnected &&
                (!Connection.MouseTracking || Native.Down(0x10))) {
                handled = true;
                if (!Copy(true)) Paste();
            }
            return IntPtr.Zero;
        }

        void Kill()
        {
            var target = ActiveSession();
            if (!Ready || switching || Plain || target == null) return;
            if (Confirm("结束终端", "“" + target.Name + "”中的程序也会停止。仅需暂时离开时，请选择断开。") &&
                Ready && target == ActiveSession())
                Bridge.Send(new { action = "kill", id = "kill", name = target.Name });
            FocusTerminal();
        }

        void PersistProfiles()
        {
            if (isolatedHome != null) return;
            try { SaveSettings(); }
            catch (IOException error) { Text("StatusLabel", "无法保存主机配置：" + error.Message); }
            catch (UnauthorizedAccessException error) { Text("StatusLabel", "无法保存主机配置：" + error.Message); }
        }

        public void SaveHost(HostProfile host)
        {
            if (switching) throw new InvalidOperationException("请先完成或取消当前终端的接管。");
            host.ForwardPorts = String.Join(", ", ForwardRule.Parse(host.ForwardPorts));
            host.IgnoredPorts = String.Join(", ", PortForwards.Parse(host.IgnoredPorts));
            if (String.IsNullOrEmpty(host.Id)) host.Id = Guid.NewGuid().ToString();
            if (host.Local && String.IsNullOrWhiteSpace(host.Label)) host.Label = "本机 WSL · " + settings.Distro;
            if (!host.Local && (String.IsNullOrWhiteSpace(host.Address) || host.Address.StartsWith("-") ||
                host.Address.Any(c => Char.IsWhiteSpace(c) || Char.IsControl(c)) ||
                String.IsNullOrWhiteSpace(host.Username) || host.Username.Any(c => Char.IsControl(c)) ||
                host.Port < 1 || host.Port > 65535)) throw new ArgumentException("请填写有效的主机地址、端口和用户名。");
            if (!host.Local) {
                host.Address = host.Address.Replace('。', '.').Replace('．', '.').Replace('｡', '.').Replace('：', ':');
            }
            int index = settings.Hosts.FindIndex(item => item.Id == host.Id);
            var previous = index >= 0 ? settings.Hosts[index] : null;
            if (previous != null && host.PinnedSessions == null) host.PinnedSessions = previous.PinnedSessions;
            bool keep = Ready && previous == SelectedHost && host.Local == previous.Local && (host.Local ||
                (host.PlainSsh == previous.PlainSsh && host.Username == previous.Username && host.Address == previous.Address && host.Port == previous.Port &&
                 (host.PrivateKey ?? "") == (previous.PrivateKey ?? "") && host.Credential() == previous.Credential()));
            if (!keep && !CanLeavePlain()) throw new InvalidOperationException("已保留当前 SSH 会话，未更改主机。");
            if (!host.Local) settings.SshSetup = false;
            if (index < 0) settings.Hosts.Add(host); else settings.Hosts[index] = host;
            if (keep) {
                // Editing labels and forwarding rules must not detach the PTY.
                SelectedHost = host;
                if (previous.DiscoverPorts != host.DiscoverPorts || previous.ConfirmPorts != host.ConfirmPorts || (previous.ForwardPorts ?? "") != host.ForwardPorts ||
                    (previous.IgnoredPorts ?? "") != host.IgnoredPorts)
                    Bridge.Forwards.Configure(host);
                RenderWorkspace(); RenderList();
                Text("StatusLabel", "已保存主机设置");
            } else {
                HostLink link;
                if (hostLinks.TryGetValue(host.Id, out link)) {
                    hostLinks.Remove(host.Id); link.Client.Dispose();
                }
            }
            ReloadHosts();
            if (!keep) SelectHost(host.Id, true);
            else PersistProfiles();
        }

        void ReloadHosts()
        {
            updatingHosts = true;
            hostPicker.ItemsSource = null; hostPicker.ItemsSource = settings.Hosts;
            hostPicker.SelectedItem = SelectedHost;
            updatingHosts = false;
        }

        bool Shortcut(Key key, ModifierKeys modifiers, bool terminalInput = false)
        {
            bool ctrl = (modifiers & ModifierKeys.Control) != 0;
            bool shift = (modifiers & ModifierKeys.Shift) != 0;
            bool ctrlShift = modifiers == (ModifierKeys.Control | ModifierKeys.Shift);
            bool alt = (modifiers & ModifierKeys.Alt) != 0;
            bool terminal = terminalInput || Terminal.IsKeyboardFocusWithin;
            if (modifiers == ModifierKeys.Alt && key == Key.F4) { Window.Close(); return true; }
            if (terminal && ((ctrlShift && key == Key.C) || (modifiers == ModifierKeys.Control && key == Key.Insert))) {
                Copy(); return true;
            }
            if (terminal && modifiers == ModifierKeys.Control && key == Key.C && Copy(true)) return true;
            if (terminal && (((modifiers == ModifierKeys.Control || ctrlShift) && key == Key.V) ||
                (modifiers == ModifierKeys.Shift && key == Key.Insert))) { Paste(); return true; }
            if (ctrlShift && key == Key.D) { Detach(); return true; }
            if (ctrlShift && key == Key.K) { FocusSearch(); return true; }
            if (ctrlShift && key == Key.B) { ToggleSidebar(); return true; }
            if (ctrlShift && key == Key.P) { ForwardDialog(); return true; }
            if (key == Key.Down && search.IsKeyboardFocusWithin && sessionList.Items.Count > 0) {
                sessionList.SelectedIndex = 0;
                sessionList.ScrollIntoView(sessionList.SelectedItem); sessionList.UpdateLayout();
                var row = sessionList.ItemContainerGenerator.ContainerFromIndex(0) as ListBoxItem;
                if (row != null) row.Focus();
                return true;
            }
            if (ctrlShift && key == Key.N) { if (Ready) NewDialog(); return true; }
            if (ctrl && !alt && key == Key.Tab) {
                var visible = sessionList.Items.Cast<Session>().ToList();
                if (visible.Count > 0) {
                    int index = visible.FindIndex(item => item.Name == ActiveName);
                    int target = index < 0 ? (shift ? visible.Count - 1 : 0) :
                        (index + (shift ? visible.Count - 1 : 1)) % visible.Count;
                    Open(visible[target]);
                }
                return true;
            }
            if (modifiers == ModifierKeys.Alt && key == Key.D0) { ReturnToPrevious(); return true; }
            if (modifiers == ModifierKeys.Alt && key >= Key.D1 && key <= Key.D9) {
                int index = key - Key.D1;
                if (sessionList.Items.Count > index) Open((Session)sessionList.Items[index]);
                return true;
            }
            if (ctrlShift && key == Key.R) { Refresh(); return true; }
            if (key == Key.Escape && (search.IsKeyboardFocusWithin || sessionList.IsKeyboardFocusWithin)) {
                search.Clear(); FocusTerminal(); return true;
            }
            if (key == Key.Enter && search.IsKeyboardFocusWithin && sessionList.Items.Count > 0) {
                Open((Session)sessionList.Items[0]); return true;
            }
            if (key == Key.Enter && sessionList.IsKeyboardFocusWithin && sessionList.SelectedItem != null) {
                Open((Session)sessionList.SelectedItem); return true;
            }
            return false;
        }

        void ThreadMessage(ref MSG message, ref bool handled)
        {
            // Filter before WPF's accelerator/navigation processing. Tab and
            // arrows belong to the native terminal while its HWND has focus.
            if (handled || closing || !Window.IsEnabled || hwndSource == null ||
                (message.hwnd != hwndSource.Handle && !Native.IsChild(hwndSource.Handle, message.hwnd))) return;
            var host = SidebarScroll.FindChild<TerminalContainer>(Terminal);
            if (message.message == 0x20a && host != null && message.hwnd == host.Handle) {
                // Consume Ctrl+wheel before the adapter scrolls its history or
                // the native terminal forwards a mouse report to vim/tmux.
                long parameter = message.wParam.ToInt64();
                handled = ZoomWheel(unchecked((short)(parameter >> 16)), (parameter & 8) != 0);
                return;
            }
            // Other Windows messages can carry 64-bit pointers or timer IDs
            // in wParam. Only keyboard messages contain a key/character code.
            if (message.message != 0x100 && message.message != 0x101 && message.message != 0x104 &&
                message.message != 0x105 && message.message != 0x102 && message.message != 0x106) return;
            bool terminalInput = host != null && message.hwnd == host.Handle;
            int virtualKey = message.wParam.ToInt32();
            if ((message.message == 0x101 || message.message == 0x105) && virtualKey == copiedKey) {
                copiedKey = 0; handled = true; return;
            }
            if (message.message == 0x100 || message.message == 0x104) {
                if (terminalInput && virtualKey == copiedKey) {
                    if ((message.lParam.ToInt64() & 0x40000000) != 0) { handled = true; return; }
                    // Its key-up may have gone to another foreground window.
                    // A fresh key-down starts a new gesture.
                    copiedKey = 0;
                }
                var modifiers = ModifierKeys.None;
                if (Native.Down(0x11)) modifiers |= ModifierKeys.Control;
                if (Native.Down(0x10)) modifiers |= ModifierKeys.Shift;
                if (Native.Down(0x12)) modifiers |= ModifierKeys.Alt;
                handled = Shortcut(KeyInterop.KeyFromVirtualKey(virtualKey), modifiers, terminalInput);
                // GetSelectedText cleared the selection. Repeated keydowns of
                // a held copy key must not turn into a remote interrupt.
                if (handled && terminalInput && virtualKey == 0x43) copiedKey = virtualKey;
            }
            if (handled) return;
            if (host == null || host.Handle == IntPtr.Zero || message.hwnd != host.Handle) return;
            Native.SendMessage(host.Handle, message.message, message.wParam, message.lParam);
            if (message.message == 0x100 || message.message == 0x104) Native.TranslateMessage(ref message);
            handled = true;
        }

        void SaveSettings()
        {
            if (Window.WindowState != WindowState.Minimized)
                settings.Maximized = maximizeOnActivation || Window.WindowState == WindowState.Maximized;
            settings.Width = Window.RestoreBounds.Width; settings.Height = Window.RestoreBounds.Height;
            var temporary = settingsPath + ".tmp";
            File.WriteAllText(temporary, new JavaScriptSerializer().Serialize(settings), new UTF8Encoding(false));
            if (File.Exists(settingsPath)) File.Replace(temporary, settingsPath, null);
            else File.Move(temporary, settingsPath);
        }
    }

    public static class Native
    {
        [StructLayout(LayoutKind.Sequential)] struct Rectangle { public int Left, Top, Right, Bottom; }
        [StructLayout(LayoutKind.Sequential)] struct MonitorInfo { public int Size; public Rectangle Monitor, Work; public uint Flags; }
        [DllImport("user32.dll")] static extern IntPtr MonitorFromWindow(IntPtr window, uint flags);
        [DllImport("user32.dll", CharSet = CharSet.Auto)] static extern bool GetMonitorInfo(IntPtr monitor, ref MonitorInfo info);
        [DllImport("dwmapi.dll")] static extern int DwmSetWindowAttribute(IntPtr hwnd, int attribute, ref int value, int size);
        [DllImport("user32.dll")] static extern short GetKeyState(int key);
        [DllImport("user32.dll")] public static extern bool IsChild(IntPtr parent, IntPtr child);
        [DllImport("user32.dll", EntryPoint = "SendMessageW", CharSet = CharSet.Unicode)] public static extern IntPtr SendMessage(IntPtr hwnd, int message, IntPtr wParam, IntPtr lParam);
        [DllImport("user32.dll")] public static extern bool TranslateMessage(ref MSG message);
        public static bool Down(int key) { return (GetKeyState(key) & 0x8000) != 0; }
        public static void DarkTitle(IntPtr handle) { int enabled = 1; DwmSetWindowAttribute(handle, 20, ref enabled, 4); }
        public static Rect WorkArea(IntPtr handle)
        {
            var info = new MonitorInfo { Size = Marshal.SizeOf(typeof(MonitorInfo)) };
            if (!GetMonitorInfo(MonitorFromWindow(handle, 2), ref info))
                throw new System.ComponentModel.Win32Exception();
            return new Rect(info.Work.Left, info.Work.Top, info.Work.Right - info.Work.Left, info.Work.Bottom - info.Work.Top);
        }
    }

    public static class Program
    {
        [STAThread]
        public static void Main(string[] args)
        {
            try {
                var application = new Application();
                var controller = new DesktopController(Path.Combine(AppDomain.CurrentDomain.BaseDirectory, "settings.json"));
                controller.Window.ShowActivated = !args.Contains("--no-activate");
                application.Run(controller.Window);
            } catch (Exception error) {
                MessageBox.Show(error.Message + "\n\n请重新运行电脑版安装器修复程序和主机配置。", "续端启动失败", MessageBoxButton.OK, MessageBoxImage.Error);
            }
        }
    }
}
