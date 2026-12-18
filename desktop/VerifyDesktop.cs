// SPDX-License-Identifier: GPL-3.0-or-later
// Runs the real WPF window and native terminal in an isolated Linux home.
using System;
using System.Diagnostics;
using System.Drawing;
using System.Drawing.Imaging;
using System.IO;
using System.Linq;
using System.Runtime.InteropServices;
using System.Text;
using System.Threading.Tasks;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Interop;
using System.Windows.Threading;
using System.Windows.Input;
using System.Windows.Controls.Primitives;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using Microsoft.Terminal.Wpf;
using System.Web.Script.Serialization;
using System.Net;
using System.Net.Sockets;

namespace ResumeTerminal
{
    public static class DesktopVerification
    {
        [DllImport("user32.dll")] static extern bool PrintWindow(IntPtr hwnd, IntPtr dc, uint flags);
        [DllImport("user32.dll")] static extern bool GetWindowRect(IntPtr hwnd, out Rect rectangle);
        [DllImport("user32.dll")] static extern bool GetKeyboardState(byte[] state);
        [DllImport("user32.dll")] static extern bool SetKeyboardState(byte[] state);
        [DllImport("user32.dll")] static extern uint GetClipboardSequenceNumber();
        [DllImport("user32.dll")] static extern IntPtr GetClipboardOwner();
        [DllImport("user32.dll")] static extern IntPtr GetOpenClipboardWindow();
        [DllImport("user32.dll")] static extern uint GetWindowThreadProcessId(IntPtr window, out uint process);
        [DllImport("user32.dll")] static extern bool ShowWindow(IntPtr window, int command);
        [DllImport("user32.dll")] static extern IntPtr GetForegroundWindow();
        [DllImport("dwmapi.dll")] static extern int DwmGetWindowAttribute(IntPtr window, int attribute, out Rect rectangle, int size);
        [StructLayout(LayoutKind.Sequential)] struct Rect { public int Left, Top, Right, Bottom; }

        static async Task Wait(Func<bool> condition, string label)
        {
            var timer = Stopwatch.StartNew();
            while (timer.ElapsedMilliseconds < 12000) {
                if (condition()) return;
                await Task.Delay(50);
            }
            throw new Exception("Timed out: " + label);
        }

        static void Assert(bool condition, string label)
        { if (!condition) throw new Exception(label); }

        static void ClickSession(DesktopController controller, string name)
        {
            var list = (ListBox)controller.Window.FindName("SessionList");
            var session = list.Items.Cast<Session>().First(item => item.Name == name);
            list.ScrollIntoView(session); list.UpdateLayout();
            var row = (ListBoxItem)list.ItemContainerGenerator.ContainerFromItem(session);
            SidebarScroll.FindChild<Button>(row).RaiseEvent(new RoutedEventArgs(Button.ClickEvent));
        }

        static void KeyMessage(DesktopController controller, int key, bool character = false)
        {
            var host = SidebarScroll.FindChild<TerminalContainer>(controller.Terminal);
            var message = new MSG { hwnd = host.Handle, message = character ? 0x102 : 0x100,
                wParam = new IntPtr(key), lParam = new IntPtr(1) };
            Assert(ComponentDispatcher.RaiseThreadMessage(ref message), "native keyboard route did not handle " + key);
        }

        // SetKeyboardState affects this verification thread, never the user's
        // global keyboard or foreground window. All messages target our HWND.
        static void WithModifiers(ModifierKeys modifiers, Action action)
        {
            var previous = new byte[256];
            Assert(GetKeyboardState(previous), "cannot read verification thread keyboard state");
            var state = new byte[256];
            if ((modifiers & ModifierKeys.Control) != 0) state[0x11] = state[0xa2] = 0x80;
            if ((modifiers & ModifierKeys.Shift) != 0) state[0x10] = state[0xa0] = 0x80;
            if ((modifiers & ModifierKeys.Alt) != 0) state[0x12] = state[0xa4] = 0x80;
            Assert(SetKeyboardState(state), "cannot set verification thread keyboard state");
            try { action(); }
            finally { Assert(SetKeyboardState(previous), "cannot restore verification thread keyboard state"); }
        }

        static void KeyChord(DesktopController controller, int key, ModifierKeys modifiers, bool repeat = false)
        {
            var host = SidebarScroll.FindChild<TerminalContainer>(controller.Terminal);
            WithModifiers(modifiers, () => {
                var down = new MSG { hwnd = host.Handle, message = 0x100,
                    wParam = new IntPtr(key), lParam = new IntPtr(1) };
                Assert(ComponentDispatcher.RaiseThreadMessage(ref down), "native chord key-down not handled: " + key);
                if (repeat) {
                    down.lParam = new IntPtr(0x40000001);
                    Assert(ComponentDispatcher.RaiseThreadMessage(ref down), "native chord repeat not handled: " + key);
                }
                var up = new MSG { hwnd = host.Handle, message = 0x101,
                    wParam = new IntPtr(key), lParam = new IntPtr(unchecked((int)0xc0000001)) };
                Assert(ComponentDispatcher.RaiseThreadMessage(ref up), "native chord key-up not handled: " + key);
            });
        }

        static bool ShellHandlesKey(DesktopController controller, IntPtr handle, int key, ModifierKeys modifiers)
        {
            bool handled = false;
            WithModifiers(modifiers, () => {
                var arguments = new object[] {
                    new MSG { hwnd = handle, message = 0x100, wParam = new IntPtr(key), lParam = new IntPtr(1) }, false };
                typeof(DesktopController).GetMethod("ThreadMessage", System.Reflection.BindingFlags.Instance |
                    System.Reflection.BindingFlags.NonPublic).Invoke(controller, arguments);
                handled = (bool)arguments[1];
            });
            return handled;
        }

        static void VerifyNonKeyboardMessages(DesktopController controller)
        {
            var filter = typeof(DesktopController).GetMethod("ThreadMessage",
                System.Reflection.BindingFlags.Instance | System.Reflection.BindingFlags.NonPublic);
            var root = new WindowInteropHelper(controller.Window).Handle;
            var host = SidebarScroll.FindChild<TerminalContainer>(controller.Terminal);
            var handles = host == null ? new[] { root } : new[] { root, host.Handle };
            foreach (var handle in handles.Where(value => value != IntPtr.Zero)) {
                // Timer IDs and application messages may carry pointer-sized
                // values. Their low bits must not turn them into shortcuts.
                foreach (int message in new[] { 0x113, 0x200, 0x8000 }) {
                    foreach (long parameter in new[] { 0x100000043L, 0x100000056L, -0x100000000L }) {
                        var arguments = new object[] { new MSG { hwnd = handle, message = message,
                            wParam = new IntPtr(parameter) }, false };
                        filter.Invoke(controller, arguments);
                        Assert(!(bool)arguments[1], "keyboard filter consumed non-keyboard message " + message);
                    }
                }
            }
            Console.WriteLine("PASS: 64-bit non-keyboard message parameters are ignored.");
        }

        static bool ShellHandlesRightClick(DesktopController controller, ModifierKeys modifiers)
        {
            bool handled = false;
            var host = SidebarScroll.FindChild<TerminalContainer>(controller.Terminal);
            WithModifiers(modifiers, () => {
                var arguments = new object[] { host.Handle, 0x204, IntPtr.Zero, new IntPtr(5 | (5 << 16)), false };
                typeof(DesktopController).GetMethod("TerminalMouse", System.Reflection.BindingFlags.Instance |
                    System.Reflection.BindingFlags.NonPublic).Invoke(controller, arguments);
                handled = (bool)arguments[4];
            });
            return handled;
        }

        static void RightClick(DesktopController controller, ModifierKeys modifiers = ModifierKeys.None)
        {
            var host = SidebarScroll.FindChild<TerminalContainer>(controller.Terminal);
            WithModifiers(modifiers, () => {
                Native.SendMessage(host.Handle, 0x204, IntPtr.Zero, new IntPtr(5 | (5 << 16)));
                Native.SendMessage(host.Handle, 0x205, IntPtr.Zero, new IntPtr(5 | (5 << 16)));
            });
        }

        static void SelectTerminalText(DesktopController controller)
        {
            var host = SidebarScroll.FindChild<TerminalContainer>(controller.Terminal);
            Native.SendMessage(host.Handle, 0x201, new IntPtr(1), new IntPtr(5 | (5 << 16)));
            Native.SendMessage(host.Handle, 0x200, new IntPtr(1), new IntPtr(350 | (65 << 16)));
            Native.SendMessage(host.Handle, 0x202, IntPtr.Zero, new IntPtr(350 | (65 << 16)));
        }

        static bool WheelMessage(DesktopController controller, int delta, bool control)
        {
            var host = SidebarScroll.FindChild<TerminalContainer>(controller.Terminal);
            var point = host.PointToScreen(new System.Windows.Point(10, 10));
            var message = new MSG { hwnd = host.Handle, message = 0x20a,
                wParam = new IntPtr(unchecked((int)((uint)(ushort)delta << 16)) | (control ? 8 : 0)),
                lParam = new IntPtr(unchecked((int)((uint)(ushort)(int)point.Y << 16)) | (ushort)(int)point.X) };
            bool handled = ComponentDispatcher.RaiseThreadMessage(ref message);
            if (!handled) Native.SendMessage(host.Handle, message.message, message.wParam, message.lParam);
            return handled;
        }

        static async Task VerifyZoom(DesktopController controller, string home, string captures, string configuration)
        {
            var terminal = controller.Terminal;
            controller.Connection.WriteInput("ZOOM_PROBE");
            await Wait(() => File.Exists(Path.Combine(home, "input.txt")), "zoom input probe starts");
            int columns = terminal.Columns, rows = terminal.Rows;
            Screenshot(controller.Window, Path.Combine(captures, "zoom-12.png"));
            Assert(WheelMessage(controller, 60, true), "precision Ctrl+wheel was not consumed");
            Assert(terminal.Columns == columns && terminal.Rows == rows, "half-notch changed font prematurely");
            Assert(WheelMessage(controller, -60, true), "reverse precision wheel was not consumed");
            Assert(terminal.Columns == columns && terminal.Rows == rows, "opposite half-notches did not cancel");
            WheelMessage(controller, 480, true);
            Assert(terminal.Columns < columns && terminal.Rows < rows, "Ctrl+wheel up did not enlarge native font");
            await Wait(() => File.ReadAllText(Path.Combine(home, "dimensions")) == terminal.Columns + " " + terminal.Rows,
                "zoom updates real PTY rows and columns");
            await Task.Delay(200);
            Screenshot(controller.Window, Path.Combine(captures, "zoom-16.png"));

            typeof(DesktopController).GetMethod("SaveSettings", System.Reflection.BindingFlags.Instance |
                System.Reflection.BindingFlags.NonPublic).Invoke(controller, new object[0]);
            var saved = new JavaScriptSerializer().Deserialize<Settings>(File.ReadAllText(configuration));
            Assert(saved.FontSize == 16, "font size was not saved to Windows settings");

            WheelMessage(controller, -12000, true);
            int minimumColumns = terminal.Columns;
            Assert(minimumColumns > columns && terminal.Rows > rows, "Ctrl+wheel down did not shrink native font");
            WheelMessage(controller, -120, true);
            Assert(terminal.Columns == minimumColumns, "minimum font size was not clamped");
            await Wait(() => File.ReadAllText(Path.Combine(home, "dimensions")) == terminal.Columns + " " + terminal.Rows,
                "small font updates real PTY size");
            await Task.Delay(200);
            Screenshot(controller.Window, Path.Combine(captures, "zoom-8.png"));
            WheelMessage(controller, 12000, true);
            int maximumColumns = terminal.Columns;
            WheelMessage(controller, 120, true);
            Assert(terminal.Columns == maximumColumns && maximumColumns < columns, "maximum font size was not clamped");
            WheelMessage(controller, -2400, true);
            Assert(terminal.Columns == columns && terminal.Rows == rows, "font did not return to original dimensions");

            var scrollbar = SidebarScroll.FindChild<ScrollBar>(terminal);
            WithModifiers(ModifierKeys.Control, () => scrollbar.RaiseEvent(new MouseWheelEventArgs(Mouse.PrimaryDevice,
                Environment.TickCount, 120) { RoutedEvent = Mouse.PreviewMouseWheelEvent }));
            Assert(terminal.Columns < columns, "WPF terminal scrollbar does not support zoom");
            WheelMessage(controller, -120, true);

            // Let the real PTY program request tracking and restore it after
            // resize. Local injection can race the zmx screen redraw.
            controller.Connection.WriteInput("\x1e");
            await Wait(() => controller.Connection.MouseTracking, "remote mouse mode enabled");
            int inputLength = File.ReadAllBytes(Path.Combine(home, "input.txt")).Length;
            WheelMessage(controller, 120, true);
            await Wait(() => File.ReadAllText(Path.Combine(home, "dimensions")) == terminal.Columns + " " + terminal.Rows &&
                controller.Connection.MouseTracking, "zoom reaches mouse-tracking PTY");
            await Task.Delay(200);
            Assert(File.ReadAllBytes(Path.Combine(home, "input.txt")).Length == inputLength,
                "Ctrl+wheel leaked mouse input to the remote application");
            Assert(!WheelMessage(controller, -120, false), "ordinary wheel was intercepted by zoom");
            await Wait(() => File.ReadAllBytes(Path.Combine(home, "input.txt")).Length > inputLength,
                "ordinary wheel still reaches mouse-tracking application");
            controller.Connection.WriteInput("\x1f");
            await Wait(() => !controller.Connection.MouseTracking, "remote mouse mode disabled");
            WheelMessage(controller, -120, true);
            Assert(terminal.Columns == columns && terminal.Rows == rows, "zoom left terminal at wrong size");
            Console.WriteLine("PASS: native Ctrl+wheel font zoom, precision deltas, limits, WPF scrollbar, real PTY resize, saved font and remote mouse isolation");
        }

        sealed class ClipboardFixture : IDisposable
        {
            [DllImport("user32.dll", SetLastError = true)] static extern bool OpenClipboard(IntPtr owner);
            [DllImport("user32.dll")] static extern bool CloseClipboard();
            [DllImport("user32.dll", SetLastError = true)] static extern bool EmptyClipboard();
            [DllImport("user32.dll", SetLastError = true)] static extern uint EnumClipboardFormats(uint format);
            [DllImport("user32.dll", SetLastError = true)] static extern IntPtr GetClipboardData(uint format);
            [DllImport("user32.dll", SetLastError = true)] static extern IntPtr SetClipboardData(uint format, IntPtr data);
            [DllImport("user32.dll", SetLastError = true)] static extern IntPtr CopyImage(IntPtr image, uint type, int cx, int cy, uint flags);
            [DllImport("gdi32.dll")] static extern bool DeleteObject(IntPtr image);
            [DllImport("kernel32.dll", SetLastError = true)] static extern IntPtr GlobalAlloc(uint flags, UIntPtr bytes);
            [DllImport("kernel32.dll", SetLastError = true)] static extern IntPtr GlobalLock(IntPtr memory);
            [DllImport("kernel32.dll")] static extern bool GlobalUnlock(IntPtr memory);
            [DllImport("kernel32.dll")] static extern IntPtr GlobalFree(IntPtr memory);
            [DllImport("kernel32.dll", SetLastError = true)] static extern UIntPtr GlobalSize(IntPtr memory);

            sealed class FormatSnapshot { public uint Format; public byte[] Bytes; public IntPtr Bitmap; }
            readonly System.Collections.Generic.List<FormatSnapshot> original = new System.Collections.Generic.List<FormatSnapshot>();
            readonly IntPtr ownerWindow;
            uint sequence;

            public ClipboardFixture(IntPtr owner)
            {
                ownerWindow = owner;
                Open();
                try {
                    for (uint format = EnumClipboardFormats(0); format != 0; format = EnumClipboardFormats(format)) {
                        // Copy actual bytes/bitmap pixels before EmptyClipboard,
                        // including custom formats; retain no lazy OLE objects.
                        IntPtr handle = GetClipboardData(format);
                        Assert(handle != IntPtr.Zero, "cannot materialize an original clipboard format before testing");
                        var item = new FormatSnapshot { Format = format };
                        if (format == 2 || format == 0x82) {
                            item.Bitmap = CopyImage(handle, 0, 0, 0, 0x2000);
                            Assert(item.Bitmap != IntPtr.Zero, "cannot preserve the original clipboard bitmap");
                        } else {
                            // Metafiles/palettes contain nested GDI handles.
                            // Stop before changing such a clipboard rather than
                            // preserving a shallow copy of an invalid handle.
                            Assert(format != 3 && format != 9 && format != 14 && format != 0x83 && format != 0x8e,
                                "original clipboard needs a GDI format this fixture cannot safely restore");
                            ulong length = GlobalSize(handle).ToUInt64();
                            Assert(length > 0 && length <= Int32.MaxValue, "cannot safely preserve original clipboard memory format");
                            IntPtr pointer = GlobalLock(handle);
                            Assert(pointer != IntPtr.Zero, "cannot lock original clipboard memory");
                            try { item.Bytes = new byte[(int)length]; Marshal.Copy(pointer, item.Bytes, 0, item.Bytes.Length); }
                            finally { GlobalUnlock(handle); }
                        }
                        original.Add(item);
                    }
                    sequence = GetClipboardSequenceNumber();
                } finally { CloseClipboard(); }
            }

            void Open()
            {
                for (int attempt = 0; !OpenClipboard(ownerWindow); attempt++) {
                    if (attempt >= 4) throw new System.ComponentModel.Win32Exception(Marshal.GetLastWin32Error(), "cannot open verification clipboard");
                    System.Threading.Thread.Sleep(30);
                }
            }

            static void SetMemory(uint format, byte[] bytes)
            {
                IntPtr memory = GlobalAlloc(0x42, new UIntPtr((uint)bytes.Length));
                Assert(memory != IntPtr.Zero, "cannot allocate verification clipboard memory");
                try {
                    IntPtr pointer = GlobalLock(memory);
                    Assert(pointer != IntPtr.Zero, "cannot lock verification clipboard memory");
                    try { Marshal.Copy(bytes, 0, pointer, bytes.Length); }
                    finally { GlobalUnlock(memory); }
                    Assert(SetClipboardData(format, memory) != IntPtr.Zero, "cannot publish verification clipboard format");
                    memory = IntPtr.Zero; // Windows now owns this handle.
                } finally { if (memory != IntPtr.Zero) GlobalFree(memory); }
            }

            void Replace(Action publish)
            {
                Open();
                try { Check(); Assert(EmptyClipboard(), "cannot empty verification clipboard"); publish(); }
                finally { CloseClipboard(); }
            }

            public void Check()
            {
                uint current = GetClipboardSequenceNumber();
                if (current != sequence && OwnedByVerification()) sequence = current;
                Assert(current == sequence,
                    "clipboard changed outside this verification; stop without overwriting the user's new copy");
            }

            static bool OwnedByVerification()
            {
                uint owner;
                GetWindowThreadProcessId(GetClipboardOwner(), out owner);
                return owner == (uint)Process.GetCurrentProcess().Id;
            }

            public void Write(Action action)
            {
                Check();
                try { action(); }
                finally { if (OwnedByVerification()) sequence = GetClipboardSequenceNumber(); }
            }

            public void SetText(string text)
            { Write(() => Replace(() => SetMemory(13, Encoding.Unicode.GetBytes(text + "\0")))); }

            public void SetImage(BitmapSource image)
            {
                var pixels = new byte[image.PixelWidth * image.PixelHeight * 4];
                image.CopyPixels(pixels, image.PixelWidth * 4, 0);
                using (var bitmap = new Bitmap(image.PixelWidth, image.PixelHeight, System.Drawing.Imaging.PixelFormat.Format32bppArgb)) {
                    var locked = bitmap.LockBits(new System.Drawing.Rectangle(0, 0, bitmap.Width, bitmap.Height),
                        ImageLockMode.WriteOnly, System.Drawing.Imaging.PixelFormat.Format32bppArgb);
                    try { Marshal.Copy(pixels, 0, locked.Scan0, pixels.Length); }
                    finally { bitmap.UnlockBits(locked); }
                    IntPtr handle = bitmap.GetHbitmap();
                    try {
                        Write(() => Replace(() => {
                            Assert(SetClipboardData(2, handle) != IntPtr.Zero, "cannot publish verification bitmap");
                            handle = IntPtr.Zero;
                        }));
                    } finally { if (handle != IntPtr.Zero) DeleteObject(handle); }
                }
            }

            public void SetFiles(string file)
            {
                byte[] name = Encoding.Unicode.GetBytes(file + "\0\0");
                var bytes = new byte[20 + name.Length];
                Buffer.BlockCopy(BitConverter.GetBytes(20), 0, bytes, 0, 4);
                Buffer.BlockCopy(BitConverter.GetBytes(1), 0, bytes, 16, 4); // DROPFILES.fWide
                Buffer.BlockCopy(name, 0, bytes, 20, name.Length);
                Write(() => Replace(() => SetMemory(15, bytes)));
            }

            public void Dispose()
            {
                // A copy by the user during any awaited operation belongs to
                // them. Never restore our old snapshot over their newer copy.
                try {
                    uint current = GetClipboardSequenceNumber();
                    if (current != sequence && !OwnedByVerification()) return;
                    sequence = current;
                    Write(() => Replace(() => {
                        foreach (var item in original) {
                            if (item.Bytes != null) SetMemory(item.Format, item.Bytes);
                            else {
                                IntPtr copy = CopyImage(item.Bitmap, 0, 0, 0, 0x2000);
                                Assert(copy != IntPtr.Zero, "cannot restore original clipboard bitmap");
                                if (SetClipboardData(item.Format, copy) == IntPtr.Zero) { DeleteObject(copy); throw new Exception("cannot restore original clipboard bitmap"); }
                            }
                        }
                    }));
                    Console.WriteLine("Original clipboard snapshot restored through Win32.");
                } finally { foreach (var item in original) if (item.Bitmap != IntPtr.Zero) DeleteObject(item.Bitmap); }
            }
        }

        static string InputText(string homeWindows)
        {
            var path = Path.Combine(homeWindows, "input.txt");
            return File.Exists(path) ? File.ReadAllText(path) : "";
        }

        static string ClipboardText()
        {
            try { return Clipboard.ContainsText() ? Clipboard.GetText() : ""; }
            catch (ExternalException) { return ""; }
        }

        static string PastedPath(string input)
        {
            Assert(input.StartsWith("\x1b[200~") && input.EndsWith("\x1b[201~") && !input.Contains("\x16"),
                "clipboard attachment sends a raw control-V or malformed bracketed path");
            string path = input.Substring(6, input.Length - 12).Trim();
            if (path.StartsWith("'") && path.EndsWith("'")) return path.Substring(1, path.Length - 2).Replace("'\\''", "'");
            return path.Trim('"');
        }

        static async Task CheckClipboardPaste(DesktopController controller, ClipboardFixture clipboard,
                                             string homeWindows, string marker, Action paste)
        {
            string text = marker + " 中文🙂\r\n第二行\t保留制表符";
            clipboard.SetText(text);
            int offset = InputText(homeWindows).Length;
            paste();
            string expected = "\x1b[200~" + text.Replace("\r\n", "\n") + "\x1b[201~";
            await Wait(() => InputText(homeWindows).Substring(offset).Contains(expected), marker + " uses Windows clipboard");
            await Task.Delay(100);
            clipboard.Check();
            Assert(InputText(homeWindows).Substring(offset) == expected,
                marker + " sends duplicate text, control-V, or an extra newline");
        }

        static async Task VerifyClipboard(DesktopController controller, string homeLinux, string homeWindows,
                                         string captures)
        {
            var window = controller.Window;
            var search = (TextBox)window.FindName("SearchBox");
            var clipboard = new ClipboardFixture(new WindowInteropHelper(window).Handle);
            Exception clipboardError = null;
            try {
                controller.Terminal.Focus();
                await CheckClipboardPaste(controller, clipboard, homeWindows, "CTRL_V",
                    () => KeyChord(controller, 0x56, ModifierKeys.Control));
                await CheckClipboardPaste(controller, clipboard, homeWindows, "CTRL_SHIFT_V",
                    () => KeyChord(controller, 0x56, ModifierKeys.Control | ModifierKeys.Shift));
                await CheckClipboardPaste(controller, clipboard, homeWindows, "SHIFT_INSERT",
                    () => KeyChord(controller, 0x2d, ModifierKeys.Shift));
                await CheckClipboardPaste(controller, clipboard, homeWindows, "TOOLBAR_PASTE",
                    () => ((Button)window.FindName("PasteButton")).RaiseEvent(new RoutedEventArgs(Button.ClickEvent)));
                await CheckClipboardPaste(controller, clipboard, homeWindows, "RIGHT_CLICK", () => RightClick(controller));

                int offset = InputText(homeWindows).Length;
                await Task.Delay(200);
                SelectTerminalText(controller);
                clipboard.Write(() => KeyChord(controller, 0x43, ModifierKeys.Control, true));
                await Wait(() => ClipboardText().Contains("终端"), "Ctrl+C copies the actual native selection");
                clipboard.Check();
                await Task.Delay(150);
                Assert(InputText(homeWindows).Length == offset, "selected Ctrl+C or its repeat interrupted the task");
                clipboard.Check();
                KeyChord(controller, 0x43, ModifierKeys.Control);
                await Wait(() => InputText(homeWindows).Substring(offset) == "\x03", "unselected Ctrl+C reaches task once");

                await Task.Delay(200);
                SelectTerminalText(controller);
                offset = InputText(homeWindows).Length;
                clipboard.SetText("RIGHT_COPY_SENTINEL");
                clipboard.Write(() => RightClick(controller));
                await Wait(() => ClipboardText().Contains("终端"), "right-click copies the actual native selection");
                clipboard.Check();
                await Task.Delay(100);
                Assert(InputText(homeWindows).Length == offset, "selection detection caused right-click to paste instead of copy");

                clipboard.SetText("搜索框粘贴验证");
                offset = InputText(homeWindows).Length;
                search.Focus();
                var rootHandle = new WindowInteropHelper(window).Handle;
                Assert(!ShellHandlesKey(controller, rootHandle, 0x56, ModifierKeys.Control), "terminal consumes search Ctrl+V");
                Assert(!ShellHandlesKey(controller, rootHandle, 0x43, ModifierKeys.Control), "terminal consumes search Ctrl+C");
                search.SelectAll(); ApplicationCommands.Paste.Execute(null, search);
                await Wait(() => search.Text == "搜索框粘贴验证", "search textbox uses Windows clipboard command");
                clipboard.SetText("SEARCH_COPY_SENTINEL");
                search.SelectAll(); clipboard.Write(() => ApplicationCommands.Copy.Execute(null, search));
                await Wait(() => ClipboardText() == "搜索框粘贴验证", "search textbox copies through its command binding");
                clipboard.Check();
                search.Clear();

                bool dialogVerified = false;
                Exception dialogError = null;
                var dialogTimer = new DispatcherTimer { Interval = TimeSpan.FromMilliseconds(100) };
                dialogTimer.Tick += async (source, e) => {
                    var dialog = Application.Current.Windows.Cast<Window>().FirstOrDefault(item => item.Owner == window);
                    if (dialog == null) return;
                    dialogTimer.Stop();
                    var field = ((StackPanel)dialog.Content).Children.OfType<TextBox>().First();
                    try {
                        field.Focus();
                        var handle = new WindowInteropHelper(dialog).Handle;
                        Assert(!ShellHandlesKey(controller, handle, 0x56, ModifierKeys.Control), "terminal consumes owned-dialog Ctrl+V");
                        Assert(!ShellHandlesKey(controller, handle, 0x43, ModifierKeys.Control), "terminal consumes owned-dialog Ctrl+C");
                        field.SelectAll(); ApplicationCommands.Paste.Execute(null, field);
                        await Wait(() => field.Text == "搜索框粘贴验证", "actual new-terminal textbox pastes through command binding");
                        clipboard.SetText("DIALOG_COPY_SENTINEL");
                        field.SelectAll(); clipboard.Write(() => ApplicationCommands.Copy.Execute(null, field));
                        await Wait(() => ClipboardText() == "搜索框粘贴验证", "actual new-terminal textbox copies through command binding");
                        clipboard.Check();
                        await Task.Delay(150);
                        Screenshot(dialog, Path.Combine(captures, "02b-dialog-clipboard.png"));
                        dialogVerified = true;
                    } catch (Exception error) { dialogError = error; }
                    finally { dialog.Close(); }
                };
                dialogTimer.Start();
                ((Button)window.FindName("NewButton")).RaiseEvent(new RoutedEventArgs(Button.ClickEvent));
                if (dialogError != null) throw dialogError;
                Assert(dialogVerified, "owned-dialog clipboard checks did not finish");
                await Task.Delay(100);
                Assert(InputText(homeWindows).Length == offset, "textbox clipboard commands reached the task");
                controller.Terminal.Focus();

                // Deliver actual ANSI modes to the native renderer and the
                // connection observer. Pass-through is checked at our hook,
                // because the offscreen HWND may lack native keyboard focus.
                controller.Connection.Receive(Convert.ToBase64String(Encoding.UTF8.GetBytes("\x1b[?1000h\x1b[?1002h\x1b[?1003h")));
                Assert(controller.Connection.MouseTracking, "native mouse tracking modes were not observed");
                Assert(!ShellHandlesRightClick(controller, ModifierKeys.None), "local paste steals a VT mouse right-click");
                await CheckClipboardPaste(controller, clipboard, homeWindows, "SHIFT_RIGHT_CLICK",
                    () => RightClick(controller, ModifierKeys.Shift));
                controller.Connection.Receive(Convert.ToBase64String(Encoding.UTF8.GetBytes("\x1b[?1000l\x1b[?1002l")));
                Assert(!controller.Connection.MouseTracking, "native mouse tracking reset was not mirrored");
                controller.Connection.Receive(Convert.ToBase64String(Encoding.UTF8.GetBytes("\x1b[?1003l")));
                Assert(!controller.Connection.MouseTracking, "mouse tracking remains after all modes were disabled");

                const int width = 48, height = 32;
                var pixels = new byte[width * height * 4];
                for (int i = 0; i < pixels.Length; i += 4) {
                    pixels[i] = 70; pixels[i + 1] = 180; pixels[i + 2] = 120; pixels[i + 3] = 255;
                }
                var image = BitmapSource.Create(width, height, 96, 96, PixelFormats.Bgra32, null, pixels, width * 4);
                image.Freeze();
                clipboard.SetImage(image);
                offset = InputText(homeWindows).Length;
                KeyChord(controller, 0x56, ModifierKeys.Control);
                await Wait(() => InputText(homeWindows).Substring(offset).Contains("\x1b[201~"), "Ctrl+V stores a Windows clipboard image in Linux");
                string imageInput = InputText(homeWindows).Substring(offset);
                string imagePath = PastedPath(imageInput);
                Assert(imagePath.StartsWith(homeLinux + "/") && imagePath.EndsWith(".png"), "clipboard image path is not an isolated Linux PNG");
                string imageWindows = Path.Combine(homeWindows, imagePath.Substring(homeLinux.Length + 1).Replace('/', '\\'));
                Assert(File.ReadAllBytes(imageWindows).Take(8).SequenceEqual(new byte[] { 137, 80, 78, 71, 13, 10, 26, 10 }),
                    "clipboard attachment file is not a PNG");
                using (var bitmap = new Bitmap(imageWindows)) {
                    Assert(bitmap.Width == width && bitmap.Height == height, "clipboard image size changed");
                    var color = bitmap.GetPixel(0, 0);
                    Assert(color.R == 120 && color.G == 180 && color.B == 70, "clipboard image pixels changed");
                }
                var temporary = Path.Combine(Path.GetTempPath(), "resume-native-clipboard-" + Guid.NewGuid().ToString("N"));
                Directory.CreateDirectory(temporary);
                try {
                    string source = Path.Combine(temporary, "截图 sample's.png");
                    var encoder = new PngBitmapEncoder(); encoder.Frames.Add(BitmapFrame.Create(image));
                    using (var output = File.Create(source)) encoder.Save(output);
                    clipboard.SetFiles(source);
                    offset = InputText(homeWindows).Length;
                    KeyChord(controller, 0x56, ModifierKeys.Control);
                    await Wait(() => InputText(homeWindows).Substring(offset).Contains("\x1b[201~"), "Ctrl+V converts a Windows copied-file path");
                    string filePath = PastedPath(InputText(homeWindows).Substring(offset));
                    string expected = "/mnt/" + Char.ToLowerInvariant(source[0]) + source.Substring(2).Replace('\\', '/');
                    Assert(filePath == expected, "copied file path lost its Windows drive, Unicode, spaces or apostrophe");
                    clipboard.Check();
                } finally { Directory.Delete(temporary, true); }
                Screenshot(window, Path.Combine(captures, "02a-clipboard-paste.png"));
                clipboard.Check();
                Console.WriteLine("PASS: real Windows clipboard text/image/files, Ctrl+V/Shift+V/Shift+Insert, toolbar/right-click, selection Ctrl+C/repeat, task Ctrl+C, textbox/dialog scope and VT mouse override");
            }
            catch (Exception error) { clipboardError = error; }
            finally {
                try { clipboard.Dispose(); }
                catch (Exception restoreError) {
                    if (clipboardError == null) clipboardError = restoreError;
                    else Console.WriteLine("Original clipboard restore also failed: " + restoreError.Message);
                }
            }
            if (clipboardError != null) System.Runtime.ExceptionServices.ExceptionDispatchInfo.Capture(clipboardError).Throw();
        }

        static T FindNamed<T>(DependencyObject parent, string name) where T : FrameworkElement
        {
            var element = parent as T;
            if (element != null && element.Name == name) return element;
            for (int i = 0; i < VisualTreeHelper.GetChildrenCount(parent); ++i) {
                var child = FindNamed<T>(VisualTreeHelper.GetChild(parent, i), name);
                if (child != null) return child;
            }
            return null;
        }

        static void Click(Window window, string name)
        {
            var button = (Button)window.FindName(name);
            Assert(button.IsEnabled && button.IsVisible, "unavailable button: " + name);
            button.RaiseEvent(new RoutedEventArgs(Button.ClickEvent));
        }

        static async Task VerifyWorkspace(DesktopController controller, string home, string captures, string configuration)
        {
            var window = controller.Window;
            var list = (ListBox)window.FindName("SessionList");
            var search = (TextBox)window.FindName("SearchBox");
            var menu = (Popup)window.FindName("MoreMenu");
            var side = (Border)window.FindName("Sidebar");
            int columns = controller.Terminal.Columns;
            double width = side.ActualWidth;
            var grip = (Thumb)window.FindName("SideGrip");
            grip.RaiseEvent(new DragDeltaEventArgs(58, 0));
            await Wait(() => side.ActualWidth > width && controller.Terminal.Columns < columns, "resize sidebar and terminal");
            Click(window, "MoreButton");
            await Wait(() => menu.IsOpen && menu.Child.IsVisible, "open terminal actions above the native HWND");
            Assert(((Button)window.FindName("KillButton")).IsVisible, "missing end action");
            Click(window, "MenuPin");
            Assert(!menu.IsOpen && ((Session)list.Items[0]).Name == "项目 A", "pin did not move to first row");
            await Task.Delay(180);
            Screenshot(window, Path.Combine(captures, "workspace-pinned.png"));
            KeyChord(controller, 0x42, ModifierKeys.Control | ModifierKeys.Shift);
            await Wait(() => !side.IsVisible && controller.Terminal.Columns > columns, "toggle sidebar");
            await Wait(() => File.ReadAllText(Path.Combine(home, "dimensions")) == controller.Terminal.Columns + " " + controller.Terminal.Rows,
                "hidden sidebar updates real PTY");
            await Task.Delay(150);
            Screenshot(window, Path.Combine(captures, "workspace-wide.png"));
            typeof(DesktopController).GetMethod("SaveSettings", System.Reflection.BindingFlags.Instance |
                System.Reflection.BindingFlags.NonPublic).Invoke(controller, null);
            var saved = new JavaScriptSerializer().Deserialize<Settings>(File.ReadAllText(configuration));
            Assert(saved.SidebarHidden && saved.SidebarWidth > width && saved.Hosts[0].PinnedSessions.Single() == "项目 A", "workspace settings lost");
            KeyChord(controller, 0x4b, ModifierKeys.Control | ModifierKeys.Shift);
            await Wait(() => side.IsVisible && search.IsVisible, "search from collapsed sidebar");
            search.Text = "项目   原生";
            Assert(list.Items.Count == 1 && ((Session)list.Items[0]).Name == "项目 A", "multi-term title search");
            Screenshot(window, Path.Combine(captures, "workspace-search.png"));
            Click(window, "ClearSearch");
            Assert(list.Items.Count == controller.Sessions.Count, "clear search");
            var row = (ListBoxItem)list.ItemContainerGenerator.ContainerFromIndex(0);
            var pin = (Button)list.ItemTemplate.FindName("PinButton", SidebarScroll.FindChild<ContentPresenter>(row));
            pin.RaiseEvent(new RoutedEventArgs(Button.ClickEvent));
            Assert(!controller.SelectedHost.PinnedSessions.Any() && controller.ActiveName == "项目 A", "unpin must preserve current connection");
            grip.RaiseEvent(new DragDeltaEventArgs(-58, 0));
            await Wait(() => controller.Terminal.Columns == columns, "restore sidebar");
            Click(window, "ZoomIn");
            Assert(controller.Terminal.Columns < columns, "font size button");
            Click(window, "FontSizeButton");
            Assert(controller.Terminal.Columns == columns, "reset font size button");
            var timer = new DispatcherTimer { Interval = TimeSpan.FromMilliseconds(250) };
            timer.Tick += (s, e) => {
                var dialog = window.OwnedWindows.Cast<Window>().FirstOrDefault();
                if (dialog == null) return;
                timer.Stop();
                Screenshot(dialog, Path.Combine(captures, "workspace-shortcuts.png"));
                dialog.Close();
            };
            timer.Start(); Click(window, "HelpButton");
            Assert(!timer.IsEnabled, "shortcuts did not open");
            Console.WriteLine("PASS: sidebar resize, collapse, search restore and clear, live PTY, persistent pin, unpin, shortcut sheet, zoom buttons and action menu.");
        }

        static void Screenshot(Window window, string path)
        {
            var hwnd = new WindowInteropHelper(window).Handle;
            Rect rectangle; GetWindowRect(hwnd, out rectangle);
            using (var bitmap = new Bitmap(rectangle.Right - rectangle.Left, rectangle.Bottom - rectangle.Top))
            using (var graphics = Graphics.FromImage(bitmap)) {
                var dc = graphics.GetHdc();
                try { Assert(PrintWindow(hwnd, dc, 2), "PrintWindow failed"); }
                finally { graphics.ReleaseHdc(dc); }
                // Windows sometimes omits the WPF surface of an offscreen
                // window. Render its live visual tree, retaining the native
                // terminal HWND and the frame captured by PrintWindow.
                window.UpdateLayout();
                var client = (FrameworkElement)VisualTreeHelper.GetChild(window, 0);
                var origin = client.PointToScreen(new System.Windows.Point());
                var dpi = PresentationSource.FromVisual(window).CompositionTarget.TransformToDevice;
                int x = (int)origin.X - rectangle.Left, y = (int)origin.Y - rectangle.Top;
                int width = (int)Math.Round(client.ActualWidth * dpi.M11);
                int height = (int)Math.Round(client.ActualHeight * dpi.M22);
                var layer = new RenderTargetBitmap(width, height, 96 * dpi.M11, 96 * dpi.M22, PixelFormats.Pbgra32);
                layer.Render(client);
                var encoder = new PngBitmapEncoder();
                encoder.Frames.Add(BitmapFrame.Create(layer));
                using (var stream = new MemoryStream()) {
                    encoder.Save(stream);
                    stream.Position = 0;
                    var host = SidebarScroll.FindChild<TerminalContainer>(window);
                    Rect native;
                    if (host != null && host.IsVisible && GetWindowRect(host.Handle, out native))
                        graphics.ExcludeClip(new Rectangle(native.Left - rectangle.Left, native.Top - rectangle.Top,
                            native.Right - native.Left, native.Bottom - native.Top));
                    using (var surface = new Bitmap(stream)) graphics.DrawImageUnscaled(surface, x, y);
                }
                bitmap.Save(path, ImageFormat.Png);
            }
        }

        static void AssertInsideWorkArea(Window window, bool maximized = false)
        {
            var handle = new WindowInteropHelper(window).Handle;
            var work = Native.WorkArea(handle);
            Rect rect;
            if (maximized) Assert(DwmGetWindowAttribute(handle, 9, out rect, Marshal.SizeOf(typeof(Rect))) == 0, "cannot read visible frame");
            else Assert(GetWindowRect(handle, out rect), "cannot read window bounds");
            Assert(rect.Left >= work.Left && rect.Top >= work.Top && rect.Right <= work.Right && rect.Bottom <= work.Bottom,
                "window outside work area: " + rect.Left + "," + rect.Top + " - " + rect.Right + "," + rect.Bottom + "; work=" + work);
            Console.WriteLine("Visible window: " + rect.Left + "," + rect.Top + " - " + rect.Right + "," + rect.Bottom + "; work=" + work);
        }

        static void VerifyCaption(Window window)
        {
            var handle = new WindowInteropHelper(window).Handle;
            Rect rect; Assert(GetWindowRect(handle, out rect), "cannot read caption bounds");
            double scale = PresentationSource.FromVisual(window).CompositionTarget.TransformToDevice.M22;
            int y = rect.Top + (int)(18 * scale);
            var hits = new System.Collections.Generic.HashSet<int>();
            for (int x = rect.Left + 16; x < rect.Right - 16; x += 3)
                hits.Add(Native.SendMessage(handle, 0x84, IntPtr.Zero, new IntPtr(unchecked((y << 16) | (x & 0xffff)))).ToInt32());
            Assert(hits.Contains(2), "native draggable caption is missing");
            Assert(hits.Contains(8) && hits.Contains(9) && hits.Contains(20),
                "native minimize/maximize/close hit targets are missing: " + String.Join(",", hits));
        }

        static int FirstRunChecks(string[] args)
        {
            var application = new Application { ShutdownMode = ShutdownMode.OnExplicitShutdown };
            var controller = new DesktopController(args[1], args[2]);
            var window = controller.Window;
            window.ShowActivated = false;
            window.SourceInitialized += (s, e) => { window.Left = -5000; window.Top = 100; };
            int result = 1, opened = 0;
            var timer = new DispatcherTimer { Interval = TimeSpan.FromMilliseconds(300) };
            timer.Tick += (s, e) => {
                var dialog = application.Windows.Cast<Window>().FirstOrDefault(item => item.Owner == window);
                if (dialog == null || !dialog.IsVisible) return;
                opened++;
                try {
                    Assert(FindNamed<TextBox>(dialog, "Address").IsVisible, "expected host address");
                    Assert(FindNamed<TextBox>(dialog, "Port").Text == "22", "expected default SSH port");
                    if (opened == 1) Screenshot(dialog, Path.Combine(args[3], "first-add.png"));
                } finally { dialog.Close(); }
            };
            window.Loaded += async (s, e) => {
                try {
                    timer.Start();
                    await Wait(() => opened == 1, "SSH-only installation opens host form");
                    await Task.Delay(400);
                    Screenshot(window, Path.Combine(args[3], "first-start.png"));
                    Assert(!controller.Ready && ((TextBlock)window.FindName("WelcomeHeading")).Text == "连接第一台主机",
                        "cancelling setup should leave an actionable welcome page");
                    Click(window, "WelcomeHost");
                    Assert(opened == 2 && controller.Hosts.Count == 1, "cancel changed host data");
                    Assert(GetForegroundWindow() != new WindowInteropHelper(window).Handle, "unexpected focus");
                    Console.WriteLine("PASS: SSH-only first run, no local backend, cancelled setup and reopen.");
                    result = 0;
                } catch (Exception error) { Console.WriteLine(error); }
                finally { timer.Stop(); window.Close(); application.Shutdown(); }
            };
            application.Run(window);
            return result;
        }

        static int WindowChecks(string[] args)
        {
            var application = new Application { ShutdownMode = ShutdownMode.OnExplicitShutdown };
            int result = 1;
            application.Startup += async (sender, e) => {
                DesktopController controller = null;
                try {
                    var serializer = new JavaScriptSerializer();
                    var settings = serializer.Deserialize<Settings>(File.ReadAllText(args[1]));
                    foreach (string scenario in new[] { "default", "saved", "oversized", "maximized" }) {
                        settings.Width = scenario == "default" ? 0 : scenario == "oversized" ? 10000 : 1260;
                        settings.Height = scenario == "default" ? 0 : scenario == "oversized" ? 10000 : 820;
                        settings.Maximized = scenario == "maximized";
                        File.WriteAllText(args[1], serializer.Serialize(settings));
                        controller = new DesktopController(args[1], args[2]);
                        var window = controller.Window;
                        window.ShowActivated = false;
                        window.Show();
                        await Task.Delay(650);
                        AssertInsideWorkArea(window, window.WindowState == WindowState.Maximized);
                        if (window.WindowState == WindowState.Normal) VerifyCaption(window);
                        if (settings.Maximized) {
                            typeof(DesktopController).GetMethod("SaveSettings", System.Reflection.BindingFlags.Instance |
                                System.Reflection.BindingFlags.NonPublic).Invoke(controller, null);
                            Assert(serializer.Deserialize<Settings>(File.ReadAllText(args[1])).Maximized,
                                "inactive startup lost the saved maximize preference");
                        }
                        Screenshot(window, Path.Combine(args[3], "window-" + scenario + ".png"));
                        var handle = new WindowInteropHelper(window).Handle;
                        if (scenario == "saved") {
                            var restored = window.RestoreBounds;
                            Native.SendMessage(handle, 0x112, new IntPtr(0xf020), IntPtr.Zero);
                            await Task.Delay(200);
                            Assert(window.WindowState == WindowState.Minimized, "native minimize failed");
                            // SW_SHOWNOACTIVATE restores the native window
                            // without bringing verification to the foreground.
                            ShowWindow(handle, 4);
                            await Task.Delay(200);
                            Assert(window.WindowState == WindowState.Normal, "native restore from minimized failed");
                            AssertInsideWorkArea(window); VerifyCaption(window);
                            Assert(Math.Abs(window.Width - restored.Width) < 2 && Math.Abs(window.Height - restored.Height) < 2,
                                "minimize/restore changed the normal window size");
                        }
                        Assert(GetForegroundWindow() != handle, "verification stole foreground focus");
                        window.Close(); controller = null;
                        Console.WriteLine("PASS: " + scenario + " preference, inactive startup, caption hit targets and placement.");
                    }
                    result = 0;
                } catch (Exception error) {
                    Console.WriteLine(error);
                    if (controller != null && controller.Window.IsVisible)
                        Screenshot(controller.Window, Path.Combine(args[3], "window-failure.png"));
                } finally {
                    if (controller != null) controller.Window.Close();
                    application.Shutdown();
                }
            };
            application.Run();
            return result;
        }

        static int HostChecks(string[] args)
        {
            var application = new Application { ShutdownMode = ShutdownMode.OnExplicitShutdown };
            var controller = new DesktopController(args[1], args[2]);
            var window = controller.Window;
            window.ShowActivated = false;
            window.SourceInitialized += (s, e) => { window.Left = -5000; window.Top = 100; };
            HandleHostSetup(application, window, args[3]);
            int result = 1, trustPrompts = 0;
            bool trust = false;
            controller.Confirm = (title, message) => {
                Assert(title == "验证 SSH 主机", "unexpected confirmation: " + title);
                Assert(message.Contains("SHA256:"), "host fingerprint missing");
                trustPrompts++;
                return trust;
            };
            controller.Hosts.First(host => host.Id == "a").Secret = HostProfile.Protect("fixture-password");
            controller.Hosts.First(host => host.Id == "b").Secret = HostProfile.Protect("fixture-passphrase");
            window.Loaded += async (s, e) => {
                try {
                    var picker = (ComboBox)window.FindName("HostPicker");
                    Assert(picker.Items.Count == 3, "saved devices not shown");
                    var dialogTimer = new DispatcherTimer { Interval = TimeSpan.FromMilliseconds(200) };
                    dialogTimer.Tick += (source, tick) => {
                        var dialog = application.Windows.Cast<Window>().FirstOrDefault(item => item.Owner == window);
                        if (dialog == null) return;
                        dialogTimer.Stop();
                        Screenshot(dialog, Path.Combine(args[3], "01-add-ssh-host.png"));
                        var auth = SidebarScroll.FindChild<ComboBox>(dialog);
                        auth.SelectedIndex = 1;
                        var options = FindNamed<Button>(dialog, "PortOptions");
                        options.RaiseEvent(new RoutedEventArgs(Button.ClickEvent));
                        dialog.UpdateLayout();
                        Assert(FindNamed<TextBox>(dialog, "PrivateKey").IsVisible && FindNamed<TextBox>(dialog, "IgnoredPorts").IsVisible,
                            "advanced SSH options not reachable");
                        Screenshot(dialog, Path.Combine(args[3], "01b-key-and-forwarding.png"));
                        dialog.Close();
                    };
                    dialogTimer.Start();
                    ((Button)window.FindName("AddHostButton")).RaiseEvent(new RoutedEventArgs(Button.ClickEvent));
                    controller.SelectHost("a");
                    await Wait(() => trustPrompts == 1 && !controller.Ready &&
                        ((TextBlock)window.FindName("HostLabel")).Text.Contains("已断开"), "reject unknown host key");
                    Console.WriteLine("PASS: rejecting an unknown SSH fingerprint prevents connection.");
                    trust = true;
                    ((Button)window.FindName("ReconnectButton")).RaiseEvent(new RoutedEventArgs(Button.ClickEvent));
                    await Wait(() => controller.Ready, "password SSH endpoint A");
                    Assert(trustPrompts == 2, "rejected fingerprint was saved");
                    controller.Attach("同名终端", false, null);
                    await Wait(() => controller.IsConnected, "create A terminal");
                    controller.Connection.WriteInput("export KEEP=A; echo $$ > shell.pid; printf A > marker; printf '\\033]2;设备 A 的工作\\007'; echo DEVICE_A_READY\r");
                    await Wait(() => File.Exists(Path.Combine(args[4], "marker")), "A shell marker");
                    string pidA = File.ReadAllText(Path.Combine(args[4], "shell.pid"));
                    await Task.Delay(300);
                    Screenshot(window, Path.Combine(args[3], "02-password-device-a.png"));
                    picker.SelectedItem = controller.Hosts.First(host => host.Id == "b");
                    await Wait(() => controller.Ready, "encrypted private key SSH endpoint B");
                    await Wait(() => controller.Sessions.Count == 0, "B must not show A sessions");
                    Assert(!controller.IsConnected && controller.ActiveName == null, "A selection leaked into B");
                    controller.Attach("同名终端", false, null);
                    await Wait(() => controller.IsConnected, "create B terminal");
                    controller.Connection.WriteInput("export KEEP=B; echo $$ > shell.pid; printf B > marker; printf '\\033]2;设备 B 的工作\\007'; echo DEVICE_B_READY\r");
                    await Wait(() => File.Exists(Path.Combine(args[5], "marker")), "B shell marker");
                    await Task.Delay(300);
                    Screenshot(window, Path.Combine(args[3], "03-private-key-device-b.png"));
                    Assert(File.ReadAllText(Path.Combine(args[4], "marker")) == "A", "B command reached A");
                    // Upload a copied Windows file through the same production bridge.
                    string upload = Path.Combine(args[3], "clipboard 中文.txt");
                    File.WriteAllText(upload, "REMOTE_FILE_UPLOAD");
                    controller.Bridge.Send(new { action = "clipboard_files", id = "file-test", generation = 2, paths = new[] { upload } });
                    await Wait(() => Directory.Exists(Path.Combine(args[5], ".cache", "resume-terminal", "clipboard")) &&
                        Directory.GetFiles(Path.Combine(args[5], ".cache", "resume-terminal", "clipboard"), "clipboard 中文.txt", SearchOption.AllDirectories).Length == 1,
                        "Windows clipboard file transferred to B");
                    Assert(!Directory.Exists(Path.Combine(args[4], ".cache", "resume-terminal", "clipboard")), "file uploaded to wrong host");
                    controller.SelectHost("a");
                    await Wait(() => controller.Ready && controller.Sessions.Count == 1, "restore A device");
                    Assert(!controller.IsConnected, "switching hosts took over a terminal without consent");
                    controller.Open(controller.Sessions.Single());
                    await Wait(() => controller.IsConnected, "reenter A");
                    controller.Connection.WriteInput("printf '%s' \"$KEEP\" > restored; echo $$ > restored.pid; echo RETURNED_TO_DEVICE_A\r");
                    await Wait(() => File.Exists(Path.Combine(args[4], "restored")), "A persistent shell");
                    Assert(File.ReadAllText(Path.Combine(args[4], "restored")) == "A", "A shell environment lost");
                    Assert(File.ReadAllText(Path.Combine(args[4], "restored.pid")) == pidA, "A task was recreated");
                    Assert(trustPrompts == 3, "trusted connection prompted again");
                    await Task.Delay(300);
                    Screenshot(window, Path.Combine(args[3], "04-device-a-restored.png"));
                    var originalHost = controller.SelectedHost;
                    var original = controller.Connection;
                    var transport = controller.Bridge;
                    controller.SaveHost(new HostProfile { Id = "a", Label = "开发环境", Address = originalHost.Address,
                        Port = originalHost.Port, Username = originalHost.Username, Secret = HostProfile.Protect(originalHost.Credential()),
                        LastSession = originalHost.LastSession, DiscoverPorts = false });
                    Assert(controller.IsConnected && controller.Connection == original && controller.Bridge == transport &&
                        controller.SelectedHost.Label == "开发环境" && transport.Forwards.Status.Contains("已关闭"),
                        "editing label/forward preferences detached the shell");
                    controller.Connection.WriteInput("echo $$ > after-edit.pid\r");
                    await Wait(() => File.Exists(Path.Combine(args[4], "after-edit.pid")), "SSH shell after edit");
                    Assert(File.ReadAllText(Path.Combine(args[4], "after-edit.pid")) == pidA, "host edit replaced the shell");
                    var secret = controller.Hosts.First(host => host.Id == "a");
                    Assert(secret.Credential() == "fixture-password" && !new JavaScriptSerializer().Serialize(secret).Contains("fixture-password"),
                        "saved credentials are not protected");
                    controller.SaveHost(new HostProfile { Id = "a", Label = "设备 A · 密码", Address = secret.Address,
                        Port = secret.Port, Username = secret.Username, Secret = HostProfile.Protect("incorrect"), LastSession = secret.LastSession });
                    await Wait(() => !controller.Ready && ((TextBlock)window.FindName("HostLabel")).Text.Contains("已断开"), "incorrect credential rejected");
                    controller.SaveHost(new HostProfile { Id = "a", Label = "设备 A · 密码", Address = secret.Address,
                        Port = secret.Port, Username = secret.Username, Secret = secret.Secret, LastSession = secret.LastSession });
                    await Wait(() => controller.Ready && controller.Sessions.Count == 1, "editing credentials recovers connection");
                    Assert(trustPrompts == 3, "saved host fingerprint was not reused");
                    typeof(DesktopController).GetMethod("SaveSettings", System.Reflection.BindingFlags.Instance |
                        System.Reflection.BindingFlags.NonPublic).Invoke(controller, null);
                    string persisted = File.ReadAllText(args[1]);
                    Assert(!persisted.Contains("fixture-password") && !persisted.Contains("fixture-passphrase"), "plaintext secret in settings");
                    var restored = new DesktopController(args[1], args[2]);
                    Assert(restored.Hosts.Count == 3 && restored.SelectedHost.Id == "a" &&
                        restored.Hosts.Where(host => !host.Local).All(host => host.LastSession == "同名终端"), "host selections did not survive reload");
                    restored.Window.Close();
                    Console.WriteLine("PASS: actual Windows host picker and add form, password and encrypted private key SSH, two independent devices with the same terminal name, clipboard upload to the selected device, fingerprint trust, persistent PID/environment after switching, and Windows-protected credentials.");
                    Console.WriteLine("PASS: rejected credentials can be corrected, trusted keys are reused, and profiles plus per-host selections reload without plaintext passwords.");
                    result = 0;
                } catch (Exception error) {
                    Console.Error.WriteLine(error);
                    Console.Error.WriteLine(((TextBlock)window.FindName("StatusLabel")).Text);
                    Screenshot(window, Path.Combine(args[3], "failure.png"));
                } finally { window.Close(); application.Shutdown(); }
            };
            application.Run(window);
            return result;
        }

        static void HandleHostSetup(Application application, Window window, string output)
        {
            var timer = new DispatcherTimer { Interval = TimeSpan.FromMilliseconds(250) };
            timer.Tick += (source, tick) => {
                var dialog = application.Windows.Cast<Window>().FirstOrDefault(w => w.Owner == window && w.Title == "主机环境检查");
                if (dialog == null || !dialog.IsVisible) return;
                var install = FindNamed<Button>(dialog, "Setup_install");
                Screenshot(dialog, Path.Combine(output, install == null ? "host-check-blocked.png" : "host-check.png"));
                (install ?? FindNamed<Button>(dialog, "Setup_plain")).RaiseEvent(new RoutedEventArgs(Button.ClickEvent));
            };
            window.Closed += (s, e) => timer.Stop();
            timer.Start();
        }

        static int ForwardChecks(string[] args)
        {
            var fixture = new JavaScriptSerializer().Deserialize<System.Collections.Generic.Dictionary<string, int>>(
                File.ReadAllText(Path.Combine(args[6], "fixtures.json")));
            var occupied = new TcpListener(IPAddress.Loopback, fixture["auto"]);
            occupied.ExclusiveAddressUse = true;
            try { occupied.Start(); }
            catch (SocketException) { occupied.Stop(); Console.WriteLine("INFO: same Windows port is already unavailable; validating fallback against it."); }
            var application = new Application { ShutdownMode = ShutdownMode.OnExplicitShutdown };
            var controller = new DesktopController(args[1], args[2]);
            var window = controller.Window;
            window.ShowActivated = false;
            window.SourceInitialized += (s, e) => { window.Left = -5000; window.Top = 100; };
            controller.Hosts.First(h => h.Id == "a").Secret = HostProfile.Protect("fixture-password");
            HandleHostSetup(application, window, args[3]);
            controller.Confirm = (title, message) => title == "验证 SSH 主机" || title == "断开普通 SSH";
            controller.Hosts.First(h => h.Id == "b").Secret = HostProfile.Protect("fixture-passphrase");
            int result = 1;
            window.Loaded += async (s, e) => {
                try {
                    controller.SelectHost("a");
                    await Wait(() => controller.Ready && controller.Bridge.Forwards != null &&
                        controller.Bridge.Forwards.Entries.Any(p => p.RemotePort == fixture["ipv6"]), "discover SSH services");
                    var forwards = controller.Bridge.Forwards;
                    Assert(!forwards.Entries.Any(p => p.RemotePort == fixture["ignored"]), "ignored port was forwarded");
                    Assert(!forwards.Entries.Any(p => p.RemotePort == fixture["dynamic"]), "absent service was discovered");
                    var auto = forwards.Entries.Single(p => p.RemotePort == fixture["auto"]);
                    var ipv6 = forwards.Entries.Single(p => p.RemotePort == fixture["ipv6"]);
                    var fixedPort = forwards.Entries.Single(p => p.RemotePort == fixture["fixed"]);
                    Assert(auto.LocalPort != auto.RemotePort, "Windows occupied port must fall back");
                    Assert(ipv6.Host == "::1", "IPv6-only target lost");
                    foreach (var entry in new[] { auto, ipv6, fixedPort }) {
                        using (var web = new WebClient()) {
                            web.Proxy = null;
                            Assert(await web.DownloadStringTaskAsync(entry.Url) == "FORWARD_OK", "real Windows HTTP through SSH failed");
                        }
                    }
                    byte[] payload = Enumerable.Range(0, 1024 * 1024).Select(i => (byte)(i % 251)).ToArray();
                    using (var web = new WebClient()) {
                        web.Proxy = null;
                        byte[] echoed = await web.UploadDataTaskAsync(auto.Url, "POST", payload);
                        Assert(payload.SequenceEqual(echoed), "large binary request/response corrupted");
                    }
                    Console.WriteLine("PASS: multiple discovered SSH services, Windows port collision fallback, IPv6-only service, fixed port overriding exclusions, and 1 MiB binary round trip.");
                    File.WriteAllText(Path.Combine(args[6], "start-extra"), "start");
                    await Wait(() => forwards.Entries.Any(p => p.RemotePort == fixture["dynamic"]), "discover newly started service");
                    File.WriteAllText(Path.Combine(args[6], "stop-extra"), "stop");
                    await Wait(() => !forwards.Entries.Any(p => p.RemotePort == fixture["dynamic"]), "remove stopped service");
                    forwards.Stop(ipv6.RemotePort);
                    await Task.Delay(5500);
                    Assert(!forwards.Entries.Any(p => p.RemotePort == ipv6.RemotePort), "stopped port was immediately rediscovered");
                    forwards.Start(fixture["ignored"]);
                    await Task.Delay(5500);
                    Assert(forwards.Entries.Any(p => p.RemotePort == fixture["ignored"]), "manual port was removed by discovery");
                    Click(window, "ForwardButton");
                    await Task.Delay(300);
                    var dialog = application.Windows.Cast<Window>().Single(w => w.Owner == window && w.Title == "端口转发");
                    Assert(window.IsEnabled, "The terminal must stay usable while forwarding is open");
                    Screenshot(dialog, Path.Combine(args[3], "forward-panel.png"));
                    var mode = FindNamed<ComboBox>(dialog, "Discovery");
                    mode.SelectedIndex = 1;
                    await Wait(() => forwards.Candidates.Any(c => c.RemotePort == auto.RemotePort), "list services without forwarding");
                    Assert(!forwards.Entries.Any(item => item.Automatic) && forwards.Entries.Any(item => item == fixedPort), "mode switch lost fixed rule");
                    await Task.Delay(100);
                    Screenshot(dialog, Path.Combine(args[3], "services-only.png"));
                    mode.SelectedIndex = 0;
                    await Wait(() => forwards.Entries.Any(p => p.RemotePort == auto.RemotePort), "resume automatic discovery");
                    auto = forwards.Entries.Single(p => p.RemotePort == fixture["auto"]);
                    await Task.Delay(150);
                    Action<string> press = name => {
                        dialog.UpdateLayout();
                        var button = FindNamed<Button>(dialog, name);
                        Assert(button != null && button.IsEnabled, "missing forward control " + name);
                        button.RaiseEvent(new RoutedEventArgs(Button.ClickEvent));
                    };
                    var localField = FindNamed<TextBox>(dialog, "LocalPort");
                    var savedField = FindNamed<CheckBox>(dialog, "SaveForward");
                    var spare = new TcpListener(IPAddress.Loopback, 0);
                    spare.ExclusiveAddressUse = true; spare.Start();
                    int chosen = ((IPEndPoint)spare.LocalEndpoint).Port;
                    press("Change" + auto.RemotePort);
                    localField.Text = chosen.ToString(); savedField.IsChecked = true;
                    press("ApplyForward");
                    await Task.Delay(150);
                    Assert(forwards.Entries.Single(p => p.RemotePort == auto.RemotePort) == auto, "collision discarded old listener");
                    Screenshot(dialog, Path.Combine(args[3], "port-in-use.png"));
                    using (var web = new WebClient()) {
                        web.Proxy = null;
                        Assert(await web.DownloadStringTaskAsync(auto.Url) == "FORWARD_OK", "failed remap broke previous listener");
                    }
                    spare.Stop();
                    press("ApplyForward");
                    await Task.Delay(150);
                    var rebound = forwards.Entries.Single(p => p.RemotePort == auto.RemotePort);
                    Assert(rebound.LocalPort == chosen && controller.SelectedHost.ForwardPorts.Contains(auto.RemotePort + ":" + chosen),
                        "explicit local port was not saved");
                    Action<int> verifyFree = port => {
                        var test = new TcpListener(IPAddress.Loopback, port);
                        test.ExclusiveAddressUse = true; test.Start(); test.Stop();
                    };
                    verifyFree(auto.LocalPort);
                    using (var web = new WebClient()) {
                        web.Proxy = null;
                        Assert(await web.DownloadStringTaskAsync(rebound.Url) == "FORWARD_OK", "explicit Windows forward failed");
                    }
                    using (var idle = new TcpClient()) {
                        idle.Connect(IPAddress.Loopback, chosen);
                        await Task.Delay(180);
                        press("Stop" + auto.RemotePort);
                        verifyFree(chosen);
                    }
                    await Task.Delay(150);
                    press("Start" + auto.RemotePort);
                    Assert(forwards.Entries.Single(p => p.RemotePort == auto.RemotePort).LocalPort == chosen, "restart lost local port");
                    await Task.Delay(150);
                    Screenshot(dialog, Path.Combine(args[3], "forward-edited.png"));
                    press("PauseAll");
                    await Task.Delay(300);
                    Assert(forwards.Paused && !forwards.Entries.Any(), "pause left listeners");
                    verifyFree(chosen);
                    Screenshot(dialog, Path.Combine(args[3], "forward-paused.png"));
                    press("PauseAll");
                    Assert(forwards.Entries.Single(p => p.RemotePort == auto.RemotePort).LocalPort == chosen, "resume lost manual rule");
                    dialog.Close();
                    controller.Attach("同名终端", false, null);
                    await Wait(() => controller.IsConnected, "connect before detaching");
                    controller.Detach();
                    await Wait(() => !controller.IsConnected && forwards.Paused, "detach closes forwarding");
                    verifyFree(chosen);
                    await Task.Delay(500);
                    Assert(!forwards.Entries.Any(), "late discovery reopened a detached port");
                    controller.Attach("同名终端", true, null);
                    await Wait(() => controller.IsConnected && !forwards.Paused, "restore after attach");
                    Assert(forwards.Entries.Single(p => p.RemotePort == auto.RemotePort).LocalPort == chosen, "reattach lost mapping");
                    Console.WriteLine("PASS: modeless panel, strict address conflicts, atomic change, fixed rule, active socket release, restart, pause and detach/reattach.");
                    Screenshot(window, Path.Combine(args[3], "forward-window.png"));
                    controller.SelectHost("local-wsl");
                    await Wait(() => controller.Ready, "switch back to WSL");
                    var probe = new TcpListener(IPAddress.Loopback, auto.LocalPort);
                    probe.ExclusiveAddressUse = true; probe.Start(); probe.Stop();
                    controller.Bridge.Forwards.Start(fixture["auto"]);
                    using (var web = new WebClient()) {
                        web.Proxy = null;
                        var local = controller.Bridge.Forwards.Entries.Single(p => p.RemotePort == fixture["auto"]);
                        Assert(await web.DownloadStringTaskAsync(local.Url) == "FORWARD_OK", "local WSL forwarding failed");
                    }
                    controller.SelectHost("a");
                    await Wait(() => controller.Ready && controller.Bridge.Forwards != null &&
                        controller.Bridge.Forwards.Entries.Any(p => p.RemotePort == fixture["ipv6"]), "rediscover after reconnect");
                    Assert(controller.Bridge.Forwards.Entries.Single(p => p.RemotePort == auto.RemotePort).LocalPort == chosen, "saved rule did not reopen");
                    Assert(!controller.Bridge.Forwards.Entries.Any(p => p.RemotePort == fixture["ignored"]), "session-only manual port persisted unexpectedly");
                    Console.WriteLine("PASS: new service discovery, stopped service cleanup, stop suppression, manual forwarding, actual WPF panel screenshot, local WSL HTTP, Windows listener cleanup, and rediscovery after switching hosts.");
                    controller.SelectHost("b");
                    await Wait(() => controller.Ready && controller.Plain && controller.IsConnected, "plain SSH after conflicting helper");
                    controller.Connection.WriteInput("echo PLAIN_OK > plain-marker\r");
                    await Wait(() => File.Exists(Path.Combine(args[5], "plain-marker")), "ordinary SSH shell input");
                    var plain = controller.Bridge.Forwards;
                    Assert(!plain.Entries.Any(), "ordinary shell unexpectedly started discovery");
                    var direct = plain.Start(fixture["auto"], local: chosen);
                    Assert(direct.Error == null && direct.LocalPort == chosen, "strict local port on ordinary SSH");
                    using (var web = new WebClient()) {
                        web.Proxy = null;
                        Assert(await web.DownloadStringTaskAsync(direct.Url) == "FORWARD_OK", "ordinary SSH -W HTTP failed");
                    }
                    Screenshot(window, Path.Combine(args[3], "plain-shell.png"));
                    controller.Detach();
                    await Wait(() => !controller.IsConnected && plain.Paused, "ordinary disconnect releases listeners");
                    verifyFree(chosen);
                    Console.WriteLine("PASS: conflicting companion preserved, fallback SSH PTY, input and HTTP over direct-tcpip without remote installation.");
                    result = 0;
                } catch (Exception error) {
                    Console.Error.WriteLine(error); Screenshot(window, Path.Combine(args[3], "forward-failure.png"));
                } finally { window.Close(); occupied.Stop(); application.Shutdown(); }
            };
            application.Run(window);
            return result;
        }

        [STAThread]
        public static int Main(string[] args)
        {
            Console.OutputEncoding = new UTF8Encoding(false);
            if (args.Length > 0 && args[0] == "--hosts-only") return HostChecks(args);
            if (args.Length > 0 && args[0] == "--forwards-only") return ForwardChecks(args);
            if (args.Length > 0 && args[0] == "--window-only") return WindowChecks(args);
            if (args.Length > 0 && args[0] == "--first-run-only") return FirstRunChecks(args);
            var application = new Application { ShutdownMode = ShutdownMode.OnExplicitShutdown };
            DesktopController controller = null;
            int exitCode = 1;
            try {
                controller = new DesktopController(args[0], args[1]);
                var window = controller.Window;
                window.ShowActivated = false;
                window.SourceInitialized += (s, initialized) => {
                    window.WindowStartupLocation = WindowStartupLocation.Manual;
                    window.Left = -5000; window.Top = 100;
                    window.Width = 1260; window.Height = 820;
                    window.WindowState = WindowState.Normal;
                };
                window.Loaded += async (sender, e) => {
                    string floodDiagnostic = "";
                    try {
                        await Wait(() => controller.Ready, "WSL bridge ready");
                        VerifyNonKeyboardMessages(controller);
                        await Task.Delay(600);
                        Screenshot(window, Path.Combine(args[2], "01-welcome.png"));
                        var dialogTimer = new DispatcherTimer { Interval = TimeSpan.FromMilliseconds(200) };
                        int createStep = 0;
                        dialogTimer.Tick += (source, tick) => {
                            var dialog = application.Windows.Cast<Window>().FirstOrDefault(item => item.Owner == window);
                            if (dialog == null) return;
                            var panel = (StackPanel)dialog.Content;
                            var fields = panel.Children.OfType<TextBox>().ToList();
                            if (createStep == 1 && !panel.Children.OfType<TextBlock>().Last().Text.Contains("工作目录不存在")) return;
                            if (createStep == 0) {
                                fields[0].Text = "项目 A"; fields[1].Text = args[1] + "/missing";
                                createStep = 1;
                            } else {
                                Assert(fields[0].Text == "项目 A" && fields[1].Text.EndsWith("/missing"), "failed creation loses form contents");
                                Screenshot(dialog, Path.Combine(args[2], "00a-create-error.png"));
                                fields[1].Text = args[1]; dialogTimer.Stop();
                            }
                            dialog.UpdateLayout();
                            Screenshot(dialog, Path.Combine(args[2], "00-new-terminal.png"));
                            var choices = panel.Children.OfType<StackPanel>().Single();
                            choices.Children.OfType<Button>().Single(button => !button.IsCancel).RaiseEvent(new RoutedEventArgs(Button.ClickEvent));
                        };
                        dialogTimer.Start();
                        ((Button)window.FindName("NewButton")).RaiseEvent(new RoutedEventArgs(Button.ClickEvent));
                        await Wait(() => controller.IsConnected, "create A");
                        var terminalOutput = new StringBuilder();
                        controller.Connection.TerminalOutput += (s, output) => terminalOutput.Append(output.Data);
                        controller.Connection.WriteInput("cat native-tab-completion-pr");
                        KeyMessage(controller, 9);
                        await Task.Delay(120);
                        KeyMessage(controller, 13);
                        await Wait(() => terminalOutput.ToString().Contains("TAB_COMPLETION_SUCCESS"), "Tab completes a real shell filename");
                        controller.Connection.WriteInput("python3 -u " + args[1] + "/demo.py\r");
                        string homeWindows = args[3];
                        await Wait(() => File.Exists(Path.Combine(homeWindows, "task.pid")), "task A starts");
                        string pid = File.ReadAllText(Path.Combine(homeWindows, "task.pid"));
                        await Task.Delay(900);
                        await VerifyZoom(controller, homeWindows, args[2], args[0]);
                        if (args.Contains("--zoom-only")) { exitCode = 0; return; }
                        controller.Connection.WriteInput("NATIVE_KEYS:");
                        KeyMessage(controller, 9);
                        await Task.Delay(100);
                        KeyMessage(controller, 27);
                        KeyMessage(controller, 38);
                        KeyMessage(controller, 13);
                        KeyMessage(controller, 75); KeyMessage(controller, 11, true);
                        KeyMessage(controller, 78); KeyMessage(controller, 14, true);
                        KeyMessage(controller, 0x4e2d, true); KeyMessage(controller, 0x6587, true);
                        KeyMessage(controller, 0xd83d, true); KeyMessage(controller, 0xde42, true);
                        await Wait(() => File.ReadAllText(Path.Combine(homeWindows, "input.txt")).Contains("NATIVE_KEYS:\t"), "native Tab reaches task");
                        Assert(!File.ReadAllText(Path.Combine(homeWindows, "input.txt")).Contains("NATIVE_KEYS:\t\t"), "Tab was sent twice");
                        await Wait(() => File.ReadAllText(Path.Combine(homeWindows, "input.txt")).Contains("\x0b\x0e"), "Ctrl+K/N input reaches task");
                        await Wait(() => File.ReadAllText(Path.Combine(homeWindows, "input.txt")).Contains("中文🙂"), "native Unicode character messages reach task intact");
                        var nativeHost = SidebarScroll.FindChild<TerminalContainer>(controller.Terminal);
                        // Select text inside our own terminal HWND; no global
                        // mouse movement or activation. Dedicated clipboard
                        // checks below preserve the user's original data.
                        await Task.Delay(200);
                        Native.SendMessage(nativeHost.Handle, 0x201, new IntPtr(1), new IntPtr(5 | (5 << 16)));
                        Native.SendMessage(nativeHost.Handle, 0x200, new IntPtr(1), new IntPtr(350 | (65 << 16)));
                        Native.SendMessage(nativeHost.Handle, 0x202, IntPtr.Zero, new IntPtr(350 | (65 << 16)));
                        var selectedText = controller.Terminal.GetSelectedText();
                        Assert(selectedText.Contains("终端"), "native mouse selection/copy produces no text: " + selectedText);
                        controller.Refresh();
                        await Wait(() => controller.Sessions.Any(item => item.Title.Contains("终端界面")), "OSC title reaches sidebar");
                        Screenshot(window, Path.Combine(args[2], "02-terminal.png"));
                        VerifyNonKeyboardMessages(controller);
                        await VerifyWorkspace(controller, homeWindows, args[2], args[0]);
                        await VerifyClipboard(controller, args[1], homeWindows, args[2]);

                        controller.Attach("项目 B", false, args[1]);
                        await Wait(() => controller.IsConnected && controller.ActiveName == "项目 B", "switch B");
                        Assert(File.ReadAllText(Path.Combine(homeWindows, "task.pid")) == pid, "switch killed A");
                        var nativeList = (ListBox)window.FindName("SessionList");
                        controller.Refresh();
                        await Wait(() => controller.Sessions.Count >= 10, "real sessions in sidebar");
                        nativeList.SelectedItem = nativeList.Items.Cast<Session>().First(item => item.Name == "项目 A");
                        await Task.Delay(150);
                        Assert(controller.ActiveName == "项目 B", "selection must only highlight a row");
                        Click(window, "PreviousButton");
                        await Wait(() => controller.IsConnected && controller.ActiveName == "项目 A", "previous session link");
                        KeyChord(controller, 0x30, ModifierKeys.Alt);
                        await Wait(() => controller.IsConnected && controller.ActiveName == "项目 B", "Alt+0 toggles back");
                        ClickSession(controller, "项目 A");
                        await Wait(() => controller.IsConnected && controller.ActiveName == "项目 A", "restore A");
                        await Task.Delay(400);
                        controller.Connection.WriteInput("中文🙂");
                        await Wait(() => File.Exists(Path.Combine(homeWindows, "input.txt")) &&
                            File.ReadAllText(Path.Combine(homeWindows, "input.txt")).Contains("中文🙂"), "real task receives UTF-8 input");
                        controller.Connection.Paste("两行草稿\n第二行");
                        await Wait(() => File.ReadAllText(Path.Combine(homeWindows, "input.txt")).Contains("\x1b[200~两行草稿\n第二行\x1b[201~"),
                                   "bracketed paste reaches task intact");
                        var paste = new string('p', 512 * 1024) + "LARGE_PASTE_END";
                        var pasteTime = Stopwatch.StartNew();
                        controller.Connection.Paste(paste);
                        Assert(pasteTime.ElapsedMilliseconds < 400, "large paste blocks window thread");
                        await Wait(() => File.ReadAllText(Path.Combine(homeWindows, "input.txt")).Contains("LARGE_PASTE_END"), "large paste reaches real task");
                        var uiWatch = Stopwatch.StartNew();
                        long lastTick = 0, maxTickGap = 0;
                        int ticks = 0;
                        var uiTimer = new DispatcherTimer(DispatcherPriority.Input) { Interval = TimeSpan.FromMilliseconds(25) };
                        uiTimer.Tick += (s, tick) => {
                            long now = uiWatch.ElapsedMilliseconds;
                            maxTickGap = Math.Max(maxTickGap, now - lastTick); lastTick = now; ticks++;
                        };
                        uiTimer.Start();
                        bool floodRestored = false;
                        string floodTail = "";
                        int floodBytes = 0;
                        controller.Connection.TerminalOutput += (s, output) => {
                            floodBytes += output.Data.Length;
                            string text = floodTail + output.Data;
                            if (text.Contains("原生终端界面")) floodRestored = true;
                            floodTail = text.Substring(Math.Max(0, text.Length - 128));
                            floodDiagnostic = "received=" + floodBytes + ", tail=" + floodTail.Replace("\x1b", "[ESC]");
                        };
                        controller.Connection.WriteInput("\x1d");
                        await Wait(() => File.Exists(Path.Combine(homeWindows, "flood.done")) && floodRestored, "continuous terminal output finishes and screen catches up");
                        await Task.Delay(400); uiTimer.Stop();
                        Assert(ticks >= 20 && maxTickGap < 400, "continuous output stalls window input: " + maxTickGap + " ms");
                        Console.WriteLine("Continuous output: " + floodBytes + " characters; maximum input timer gap " + maxTickGap + " ms");
                        var search = (TextBox)window.FindName("SearchBox");
                        var list = (ListBox)window.FindName("SessionList");
                        search.Text = "终端界面";
                        Assert(list.Items.Count == 1, "sidebar title filter");
                        search.Clear();
                        Assert(list.Items.Count >= 10, "sidebar filter clears");
                        window.Width = 850; window.Height = 540;
                        await Task.Delay(800);
                        Screenshot(window, Path.Combine(args[2], "03-compact.png"));
                        await Wait(() => File.ReadAllText(Path.Combine(homeWindows, "dimensions")).Contains(controller.Terminal.Columns.ToString()),
                                   "native resize must reach the actual task");

                        ((Button)window.FindName("DetachButton")).RaiseEvent(new RoutedEventArgs(Button.ClickEvent));
                        await Wait(() => !controller.IsConnected && controller.Terminal.Visibility == Visibility.Collapsed, "detach button");
                        await Task.Delay(300);
                        Screenshot(window, Path.Combine(args[2], "04-detached.png"));

                        int takeoverPrompts = 0;
                        var confirmDialog = controller.Confirm;
                        controller.Confirm = (title, message) => { takeoverPrompts++; return false; };
                        var scroll = SidebarScroll.FindChild<ScrollViewer>(list);
                        scroll.ScrollToVerticalOffset(0); await Task.Delay(80);
                        var samples = new System.Collections.Generic.List<double>();
                        EventHandler sample = (s, frame) => samples.Add(scroll.VerticalOffset);
                        System.Windows.Media.CompositionTarget.Rendering += sample;
                        list.RaiseEvent(new MouseWheelEventArgs(Mouse.PrimaryDevice, Environment.TickCount, -120) {
                            RoutedEvent = Mouse.PreviewMouseWheelEvent });
                        await Task.Delay(50);
                        Screenshot(window, Path.Combine(args[2], "05a-wheel-middle.png"));
                        await Task.Delay(180);
                        System.Windows.Media.CompositionTarget.Rendering -= sample;
                        double offset = scroll.VerticalOffset;
                        Assert(offset > 0 && offset < 100, "one wheel notch must move pixels, not whole cards/pages");
                        Assert(samples.Distinct().Count() > 2 && samples.Any(value => value > 0 && value < offset), "wheel must render intermediate positions");
                        controller.Refresh(); await Task.Delay(3500);
                        Assert(Math.Abs(scroll.VerticalOffset - offset) < 1, "automatic refresh resets scroll position");
                        var thumb = SidebarScroll.FindChild<Thumb>(scroll);
                        thumb.RaiseEvent(new DragStartedEventArgs(0, 0));
                        thumb.RaiseEvent(new DragDeltaEventArgs(0, 45));
                        thumb.RaiseEvent(new DragCompletedEventArgs(0, 45, false));
                        list.RaiseEvent(new MouseButtonEventArgs(Mouse.PrimaryDevice, Environment.TickCount, MouseButton.Left) {
                            RoutedEvent = Mouse.PreviewMouseUpEvent, Source = thumb });
                        await Task.Delay(300);
                        Assert(scroll.VerticalOffset > offset, "dragging the actual scrollbar must move the viewport");
                        Assert(!controller.IsConnected && takeoverPrompts == 0, "scrollbar release must not enter/prompt for selected terminal");
                        Screenshot(window, Path.Combine(args[2], "05-sidebar-scroll.png"));

                        var settings = new JavaScriptSerializer().Deserialize<Settings>(File.ReadAllText(args[0]));
                        using (var owner = new BridgeClient(settings, args[1])) {
                            var owned = new TaskCompletionSource<bool>();
                            owner.Message += message => {
                                if (Convert.ToString(message["type"]) == "ready")
                                    owner.Send(new { action = "attach", generation = 1, name = "检查终端 04", existing = true });
                                if (Convert.ToString(message["type"]) == "attached") owned.TrySetResult(true);
                            };
                            owner.StartReading();
                            await Wait(() => owned.Task.IsCompleted, "other device owns a real terminal");
                            controller.Confirm = (title, message) => { takeoverPrompts++; return confirmDialog(title, message); };
                            var cancelTimer = new DispatcherTimer { Interval = TimeSpan.FromMilliseconds(200) };
                            cancelTimer.Tick += (source, tick) => {
                                var dialog = application.Windows.Cast<Window>().FirstOrDefault(item => item.Owner == window);
                                if (dialog == null) return;
                                cancelTimer.Stop();
                                Screenshot(dialog, Path.Combine(args[2], "06-takeover-cancel.png"));
                                var choices = ((StackPanel)dialog.Content).Children.OfType<StackPanel>().Single();
                                choices.Children.OfType<Button>().Single(button => button.IsCancel)
                                    .RaiseEvent(new RoutedEventArgs(Button.ClickEvent));
                            };
                            cancelTimer.Start();
                            ClickSession(controller, "检查终端 04");
                            await Wait(() => takeoverPrompts == 1 && !controller.IsConnected &&
                                controller.Terminal.Visibility == Visibility.Collapsed, "cancel takeover returns to browsing");
                            list.RaiseEvent(new MouseButtonEventArgs(Mouse.PrimaryDevice, Environment.TickCount, MouseButton.Left) {
                                RoutedEvent = Mouse.PreviewMouseUpEvent, Source = thumb });
                            await Task.Delay(300);
                            Assert(takeoverPrompts == 1 && !controller.IsConnected, "release after cancel reopens takeover prompt");
                            ClickSession(controller, "项目 A");
                            await Wait(() => controller.IsConnected && controller.ActiveName == "项目 A", "choose a different terminal after cancel");
                            cancelTimer.Start();
                            ClickSession(controller, "检查终端 04");
                            await Wait(() => takeoverPrompts == 2 && ((TextBlock)window.FindName("StatusLabel")).Text.Contains("已取消接管"), "cancel while connected");
                            Assert(controller.IsConnected && controller.ActiveName == "项目 A", "cancel takeover disconnects current terminal");
                            controller.Connection.WriteInput("AFTER_CANCEL_CURRENT_ALIVE");
                            await Wait(() => File.ReadAllText(Path.Combine(homeWindows, "input.txt")).Contains("AFTER_CANCEL_CURRENT_ALIVE"), "typing after cancelled handoff");
                            Screenshot(window, Path.Combine(args[2], "06a-cancel-keeps-current.png"));
                            controller.Detach();
                            await Wait(() => !controller.IsConnected && controller.Terminal.Visibility == Visibility.Collapsed, "detach after selection check");
                        }
                        string heartbeat = File.ReadAllText(Path.Combine(homeWindows, "heartbeat"));
                        await Task.Delay(500);
                        Assert(File.ReadAllText(Path.Combine(homeWindows, "heartbeat")) != heartbeat, "detach stops background task");
                        ((Button)window.FindName("ReconnectButton")).RaiseEvent(new RoutedEventArgs(Button.ClickEvent));
                        await Wait(() => controller.IsConnected, "reconnect button");
                        var processField = typeof(BridgeClient).GetField("process", System.Reflection.BindingFlags.Instance | System.Reflection.BindingFlags.NonPublic);
                        ((Process)processField.GetValue(controller.Bridge)).Kill();
                        await Wait(() => !controller.Ready && controller.Terminal.Visibility == Visibility.Collapsed, "bridge failure UI");
                        Screenshot(window, Path.Combine(args[2], "07-host-disconnected.png"));
                        var reconnect = (Button)window.FindName("ReconnectButton");
                        Assert(reconnect.IsVisible && reconnect.IsEnabled && Convert.ToString(reconnect.Content).Contains("主机"), "host reconnect must be available after failure");
                        reconnect.RaiseEvent(new RoutedEventArgs(Button.ClickEvent));
                        await Wait(() => controller.Ready && controller.Sessions.Any(item => item.Name == "项目 A" && item.Clients == 0), "host retry restores live list");
                        reconnect.RaiseEvent(new RoutedEventArgs(Button.ClickEvent));
                        await Wait(() => controller.IsConnected && controller.ActiveName == "项目 A", "terminal retry after host recovery");
                        controller.Connection.WriteInput("AFTER_HOST_RECOVERY");
                        await Wait(() => File.ReadAllText(Path.Combine(homeWindows, "input.txt")).Contains("AFTER_HOST_RECOVERY"), "task responds after host recovery");
                        ClickSession(controller, "项目 B");
                        await Wait(() => controller.IsConnected && controller.ActiveName == "项目 B", "open shell to exit");
                        controller.Connection.WriteInput("exit\r");
                        await Wait(() => !controller.IsConnected && !controller.Sessions.Any(item => item.Name == "项目 B"), "task exits and list removes it");
                        Assert(((Button)window.FindName("ReconnectButton")).Visibility == Visibility.Collapsed &&
                            ((TextBlock)window.FindName("CurrentSubtitle")).Text.Contains("已结束"), "ended task offered a reconnect/ongoing-task status");
                        ClickSession(controller, "检查终端 08");
                        await Wait(() => controller.IsConnected && controller.ActiveName == "检查终端 08", "open terminal to end");
                        controller.Confirm = confirmDialog;
                        var endTimer = new DispatcherTimer { Interval = TimeSpan.FromMilliseconds(200) };
                        bool endAccepted = false;
                        endTimer.Tick += (s, tick) => {
                            var dialog = application.Windows.Cast<Window>().FirstOrDefault(item => item.Owner == window);
                            if (dialog == null) return;
                            endTimer.Stop(); Screenshot(dialog, Path.Combine(args[2], "08-end-confirm.png"));
                            var choices = ((StackPanel)dialog.Content).Children.OfType<StackPanel>().Single();
                            choices.Children.OfType<Button>().Single(button => button.IsCancel != endAccepted)
                                .RaiseEvent(new RoutedEventArgs(Button.ClickEvent));
                        };
                        endTimer.Start();
                        ((Button)window.FindName("KillButton")).RaiseEvent(new RoutedEventArgs(Button.ClickEvent));
                        Assert(controller.IsConnected && controller.ActiveName == "检查终端 08", "cancel end terminates a task");
                        endAccepted = true; endTimer.Start();
                        ((Button)window.FindName("KillButton")).RaiseEvent(new RoutedEventArgs(Button.ClickEvent));
                        await Wait(() => !controller.IsConnected && !controller.Sessions.Any(item => item.Name == "检查终端 08"), "explicit end removes terminal");
                        ClickSession(controller, "项目 A");
                        await Wait(() => controller.IsConnected && controller.ActiveName == "项目 A", "return after ended task");
                        await Task.Delay(300);
                        Screenshot(window, Path.Combine(args[2], "09-final-window.png"));
                        window.Close();
                        heartbeat = File.ReadAllText(Path.Combine(homeWindows, "heartbeat"));
                        await Task.Delay(700);
                        Assert(File.ReadAllText(Path.Combine(homeWindows, "heartbeat")) != heartbeat, "window close stops task");
                        Assert(File.ReadAllText(Path.Combine(homeWindows, "task.pid")) == pid, "task PID changed");
                        Console.WriteLine("PASS: native Tab/shell completion, navigation/control keys, mouse selection, smooth pixel scrolling, scrollbar release, stable refresh, explicit row clicks, inline creation errors, safe takeover cancellation, host recovery, Unicode/large paste, busy output, resize, task exit/end and persistence");
                        exitCode = 0;
                    } catch (Exception error) {
                        var inputFile = Path.Combine(args[3], "input.txt");
                        if (File.Exists(inputFile)) Console.WriteLine("Native input bytes: " + BitConverter.ToString(File.ReadAllBytes(inputFile).Take(160).ToArray()));
                        Console.WriteLine("Flood files: started=" + File.Exists(Path.Combine(args[3], "flood.started")) + ", done=" + File.Exists(Path.Combine(args[3], "flood.done")));
                        Console.WriteLine(floodDiagnostic);
                        Console.WriteLine(((TextBlock)window.FindName("StatusLabel")).Text);
                        Screenshot(window, Path.Combine(args[2], "failure.png"));
                        Console.WriteLine(error.ToString());
                    }
                    finally { if (window.IsVisible) window.Close(); application.Shutdown(); }
                };
                application.Run(window);
            } catch (Exception error) {
                Console.WriteLine(error.ToString());
                if (controller != null && controller.Bridge != null) controller.Bridge.Dispose();
            }
            return exitCode;
        }
    }
}
