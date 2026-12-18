// SPDX-License-Identifier: GPL-3.0-or-later
using System;
using System.Collections;
using System.Collections.Generic;
using System.Linq;
using System.Net;
using System.Net.Sockets;
using System.Threading;
using System.Threading.Tasks;

namespace ResumeTerminal
{
    // An omitted local port means "prefer the same number, then any free port".
    // An explicit local port is a contract, including when the two numbers match.
    public sealed class ForwardRule
    {
        public readonly int Remote, Local;
        public ForwardRule(int remote, int local = 0)
        {
            if (remote < 1 || remote > 65535 || local < 0 || local > 65535)
                throw new ArgumentException("端口范围是 1–65535。");
            Remote = remote; Local = local;
        }
        public override string ToString() { return Remote + (Local == 0 ? "" : ":" + Local); }

        public static int Port(string token)
        {
            int port;
            if (String.IsNullOrEmpty(token) || token.Any(c => c < '0' || c > '9') ||
                !Int32.TryParse(token, out port) || port < 1 || port > 65535)
                throw new ArgumentException("端口范围是 1–65535，请检查 “" + token + "”。");
            return port;
        }

        public static List<ForwardRule> Parse(string text, bool allowLocal = true)
        {
            var result = new List<ForwardRule>();
            foreach (string token in (text ?? "").Split(new[] { ',', '，', ' ', '\t', '\r', '\n' }, StringSplitOptions.RemoveEmptyEntries)) {
                string[] parts = token.Split(':', '：');
                if (parts.Length > (allowLocal ? 2 : 1))
                    throw new ArgumentException(allowLocal ? "请使用 远端:本机，例如 3000:13000。" : "忽略列表只填写远端端口。");
                var rule = new ForwardRule(Port(parts[0]), parts.Length == 2 ? Port(parts[1]) : 0);
                var previous = result.FirstOrDefault(r => r.Remote == rule.Remote);
                if (previous != null) {
                    if (previous.Local == rule.Local) continue;
                    throw new ArgumentException("远端 " + rule.Remote + " 有两条不同的转发规则。");
                }
                if (rule.Local != 0 && result.Any(r => r.Local == rule.Local))
                    throw new ArgumentException("本机 " + rule.Local + " 只能分配给一个远端端口。");
                result.Add(rule);
            }
            return result;
        }
    }

    public sealed class ForwardEntry
    {
        public int RemotePort { get; set; }
        public int LocalPort { get; set; }
        public int RequestedPort { get; set; }
        public string Host { get; set; }
        public string Process { get; set; }
        public bool Automatic { get; set; }
        public string Error { get; set; }
        public string LastIssue { get; set; }
        public string RuleIssue { get; set; }
        internal TcpListener Listener;
        public string Url { get { return "http://127.0.0.1:" + LocalPort + "/"; } }
    }

    public sealed class PortForwards : IDisposable
    {
        readonly BridgeClient bridge;
        readonly bool allowDiscovery;
        readonly object gate = new object();
        readonly Dictionary<int, ForwardEntry> entries = new Dictionary<int, ForwardEntry>();
        readonly Dictionary<string, Tunnel> streams = new Dictionary<string, Tunnel>();
        readonly Dictionary<int, ForwardEntry> stopped = new Dictionary<int, ForwardEntry>();
        readonly Dictionary<int, ForwardEntry> suspended = new Dictionary<int, ForwardEntry>();
        Dictionary<int, int> fixedPorts = new Dictionary<int, int>();
        HashSet<int> ignored = new HashSet<int>();
        List<ForwardEntry> candidates = new List<ForwardEntry>();
        readonly Timer timer;
        bool closed, discovering, confirm, detached;
        string scanId;
        DateTime scanStarted;
        public bool Paused { get; private set; }
        public string Status { get; private set; }
        public event Action Changed;
        public List<ForwardEntry> Entries { get { lock (gate) return entries.Values.OrderBy(e => e.RemotePort).ToList(); } }
        public List<ForwardEntry> Stopped { get { lock (gate) return stopped.Values.OrderBy(e => e.RemotePort).ToList(); } }
        public List<ForwardEntry> Candidates { get { lock (gate) return candidates.ToList(); } }

        public static List<int> Parse(string text)
        { return ForwardRule.Parse(text, false).Select(r => r.Remote).ToList(); }

        public PortForwards(BridgeClient bridge, bool allowDiscovery = true)
        {
            this.bridge = bridge; this.allowDiscovery = allowDiscovery;
            timer = new Timer(_ => Refresh(), null, Timeout.Infinite, 5000);
        }

        void Notify() { var callback = Changed; if (callback != null) callback(); }

        public void Refresh()
        {
            lock (gate) {
                if (closed || Paused || !discovering ||
                    (scanId != null && (DateTime.UtcNow - scanStarted).TotalSeconds < 9)) return;
                scanId = Guid.NewGuid().ToString("N");
                scanStarted = DateTime.UtcNow;
                bridge.Send(new { action = "ports", id = scanId });
            }
        }

        void ResetDiscovery()
        {
            scanId = null;
            candidates.Clear();
            Status = Paused ? (detached ? "断开时已释放端口，进入终端后恢复" : "已暂停，所有本机监听均已释放") :
                discovering ? "正在发现开发服务…" : allowDiscovery ? "自动发现已关闭" : "普通 SSH · 支持手动和固定转发";
            timer.Change(!Paused && discovering ? 0 : Timeout.Infinite, 5000);
        }

        // Only update changed rules. Unrelated profile edits must not drop open streams.
        public void Configure(HostProfile host)
        {
            var desired = ForwardRule.Parse(host.ForwardPorts).ToDictionary(r => r.Remote, r => r.Local);
            var excluded = new HashSet<int>(Parse(host.IgnoredPorts)) { host.Port };
            lock (gate) {
                if (closed) return;
                ignored = excluded;
                discovering = allowDiscovery && host.DiscoverPorts; confirm = host.ConfirmPorts;
                foreach (int port in fixedPorts.Keys.Except(desired.Keys).ToList()) {
                    Remove(port); suspended.Remove(port); stopped.Remove(port);
                }
                foreach (var item in entries.Values.Where(e => e.Automatic && !desired.ContainsKey(e.RemotePort) &&
                             (!discovering || confirm || ignored.Contains(e.RemotePort))).ToList()) Remove(item.RemotePort);
                foreach (var rule in desired.OrderBy(pair => pair.Value == 0)) {
                    int previous;
                    if (fixedPorts.TryGetValue(rule.Key, out previous) && previous == rule.Value) continue;
                    stopped.Remove(rule.Key);
                    var entry = new ForwardEntry { RemotePort = rule.Key, RequestedPort = rule.Value, Host = "localhost" };
                    if (Paused) suspended[rule.Key] = entry;
                    else {
                        // Keep a working old address and show the unapplied saved rule if binding fails.
                        ForwardEntry current;
                        if (entries.TryGetValue(rule.Key, out current)) entry.Host = current.Host;
                        var applied = Bind(entry, true);
                        if (applied.Error != null && current != null && current.Listener != null) {
                            current.RuleIssue = "新规则未生效：" + applied.Error;
                            current.Automatic = false;
                            current.RequestedPort = entry.RequestedPort;
                        }
                    }
                }
                fixedPorts = desired;
                ResetDiscovery();
            }
            Notify();
        }

        // Interactive edits have already bound the listener. Changing persistence
        // here must not restart it, even when a fixed rule becomes temporary.
        public void UpdateSaved(List<ForwardRule> saved)
        {
            lock (gate) fixedPorts = saved.ToDictionary(r => r.Remote, r => r.Local);
            Notify();
        }

        // A manual pause survives terminal switches. A disconnect pause ends on reattach.
        public void Pause(bool onDetach = false)
        {
            lock (gate) {
                if (closed || Paused) return;
                Paused = true; detached = onDetach;
                foreach (var entry in entries.Values.ToList()) {
                    if (!entry.Automatic) suspended[entry.RemotePort] = entry;
                    Remove(entry.RemotePort);
                }
                ResetDiscovery();
            }
            Notify();
        }

        public void Resume(bool onAttach = false)
        {
            lock (gate) {
                if (closed || !Paused || (onAttach && !detached)) return;
                Paused = detached = false;
                foreach (var item in suspended.Values.OrderBy(e => e.RequestedPort == 0))
                    Bind(NewEntry(item.RemotePort, item.Host, false, item.Process, item.RequestedPort), false);
                suspended.Clear();
                ResetDiscovery();
            }
            Notify();
        }

        static ForwardEntry NewEntry(int port, string host, bool automatic, string process, int requested)
        {
            new ForwardRule(port, requested);
            return new ForwardEntry { RemotePort = port, Host = host, Automatic = automatic, Process = process, RequestedPort = requested };
        }

        public ForwardEntry Start(int port, string host = "localhost", bool automatic = false, string process = "", int local = 0)
        {
            var entry = NewEntry(port, host, automatic, process, local);
            lock (gate) {
                if (closed || Paused) { entry.Error = "请先恢复转发。"; return entry; }
                ForwardEntry old;
                if (entries.TryGetValue(port, out old) && host == "localhost") entry.Host = old.Host;
                stopped.Remove(port);
                entry = Bind(entry, true);
            }
            Notify();
            return entry;
        }

        static TcpListener Listen(int port)
        {
            var listener = new TcpListener(IPAddress.Loopback, port);
            try {
                listener.ExclusiveAddressUse = true;
                listener.Start();
                return listener;
            } catch { listener.Stop(); throw; }
        }

        // Bind first. An unsuccessful interactive edit leaves the working listener and clients intact.
        ForwardEntry Bind(ForwardEntry entry, bool keepOnFailure)
        {
            int port = entry.RemotePort;
            ForwardEntry old;
            entries.TryGetValue(port, out old);
            if (old != null && old.Listener != null && (entry.Automatic ||
                (old.Host == entry.Host && (entry.RequestedPort == old.LocalPort ||
                 (entry.RequestedPort == 0 && (old.RequestedPort == 0 || old.LocalPort == port)))))) {
                if (!entry.Automatic) { old.Automatic = false; old.RequestedPort = entry.RequestedPort; old.RuleIssue = null; }
                return old;
            }
            try {
                if (entry.RequestedPort != 0) entry.Listener = Listen(entry.RequestedPort);
                else {
                    try { entry.Listener = Listen(port); }
                    catch (SocketException) { entry.Listener = Listen(0); }
                }
                entry.LocalPort = ((IPEndPoint)entry.Listener.LocalEndpoint).Port;
            } catch (SocketException error) {
                var conflict = entries.Values.FirstOrDefault(e => e.LocalPort != 0 && e.LocalPort == entry.RequestedPort);
                entry.Error = conflict != null ? "本机 " + entry.RequestedPort + " 正在转发远端 " + conflict.RemotePort + "。" :
                    entry.RequestedPort != 0 && (error.SocketErrorCode == SocketError.AddressAlreadyInUse || error.SocketErrorCode == SocketError.AccessDenied) ?
                    "本机 " + entry.RequestedPort + " 已占用或被系统保留，请换一个端口或留空。" : error.Message;
                if (old != null && old.Listener != null && keepOnFailure) return entry;
            }
            Remove(port);
            entries[port] = entry;
            if (entry.Listener != null) Task.Run(() => Accept(entry));
            return entry;
        }

        async Task Accept(ForwardEntry entry)
        {
            try {
                while (true) {
                    var socket = await entry.Listener.AcceptTcpClientAsync().ConfigureAwait(false);
                    var key = Guid.NewGuid().ToString("N");
                    var tunnel = new Tunnel(this, key, socket, entry);
                    lock (gate) {
                        ForwardEntry current;
                        if (closed || !entries.TryGetValue(entry.RemotePort, out current) || current != entry) { socket.Close(); return; }
                        streams[key] = tunnel;
                        bridge.Send(new { action = "forward_open", stream = key, host = entry.Host, port = entry.RemotePort });
                    }
                    tunnel.Run();
                }
            } catch (Exception error) {
                if (!(error is ObjectDisposedException || error is SocketException || error is InvalidOperationException)) throw;
                lock (gate) {
                    ForwardEntry current;
                    if (closed || !entries.TryGetValue(entry.RemotePort, out current) || current != entry) return;
                    Remove(entry.RemotePort);
                    entry.Listener = null; entry.LocalPort = 0; entry.Error = error.Message;
                    entries[entry.RemotePort] = entry;
                }
                Notify();
            }
        }

        void Remove(int port)
        {
            ForwardEntry entry;
            if (!entries.TryGetValue(port, out entry)) return;
            entries.Remove(port);
            if (entry.Listener != null) entry.Listener.Stop();
            foreach (var stream in streams.Values.Where(s => s.Entry == entry).ToList()) stream.Close(true);
        }

        public void Stop(int port, bool ignore = true)
        {
            lock (gate) {
                ForwardEntry entry;
                if (ignore && entries.TryGetValue(port, out entry)) {
                    stopped[port] = entry;
                    candidates.RemoveAll(c => c.RemotePort == port);
                }
                Remove(port);
            }
            Notify();
        }

        public bool Handle(Dictionary<string, object> message)
        {
            string kind = Convert.ToString(message["type"]);
            if (kind == "ports") {
                lock (gate) {
                    if (closed || Paused || !discovering || scanId == null ||
                        !message.ContainsKey("id") || Convert.ToString(message["id"]) != scanId) return true;
                    scanId = null;
                    if (!message.ContainsKey("ports")) Status = "自动发现暂不可用，仍可手动添加";
                    else {
                        var services = ((IEnumerable)message["ports"]).Cast<Dictionary<string, object>>().Select(item => new ForwardEntry {
                            RemotePort = Convert.ToInt32(item["port"]), Host = Convert.ToString(item["host"]),
                            Process = Convert.ToString(item["process"]), Automatic = !confirm && Convert.ToBoolean(item["automatic"])
                        }).Where(e => e.RemotePort > 0 && e.RemotePort <= 65535 &&
                            !ignored.Contains(e.RemotePort) && !fixedPorts.ContainsKey(e.RemotePort) && !stopped.ContainsKey(e.RemotePort)).ToList();
                        candidates = services.Where(e => !e.Automatic).ToList();
                        foreach (var entry in entries.Values.Where(e => e.Automatic).ToList())
                            if (!services.Any(s => s.RemotePort == entry.RemotePort && s.Host == entry.Host && s.Automatic)) Remove(entry.RemotePort);
                        foreach (var entry in services.Where(e => e.Automatic)) Bind(entry, true);
                        Status = "每 5 秒自动发现";
                    }
                }
                Notify(); return true;
            }
            if (!kind.StartsWith("forward_")) return false;
            Tunnel tunnel;
            lock (gate) streams.TryGetValue(Convert.ToString(message["stream"]), out tunnel);
            if (tunnel != null) tunnel.Handle(kind, message);
            return true;
        }

        public void Dispose()
        {
            lock (gate) {
                if (closed) return;
                closed = true; timer.Dispose();
                foreach (var port in entries.Keys.ToList()) Remove(port);
                candidates.Clear(); stopped.Clear(); suspended.Clear();
                Status = "主机连接已断开";
            }
            Notify();
        }

        sealed class Tunnel
        {
            readonly PortForwards owner;
            readonly string key;
            readonly TcpClient client;
            readonly SemaphoreSlim ready = new SemaphoreSlim(0, 1), ack = new SemaphoreSlim(0, 1);
            readonly CancellationTokenSource cancel = new CancellationTokenSource();
            int closed;
            public readonly ForwardEntry Entry;
            public Tunnel(PortForwards owner, string key, TcpClient client, ForwardEntry entry)
            { this.owner = owner; this.key = key; this.client = client; Entry = entry; }

            public async void Run()
            {
                try {
                    if (!await ready.WaitAsync(10000, cancel.Token).ConfigureAwait(false)) { Close(); return; }
                    byte[] buffer = new byte[32768];
                    client.NoDelay = true;
                    var socket = client.GetStream();
                    while (!cancel.IsCancellationRequested) {
                        int count = await socket.ReadAsync(buffer, 0, buffer.Length, cancel.Token).ConfigureAwait(false);
                        if (count == 0) { owner.bridge.Send(new { action = "forward_eof", stream = key }); return; }
                        owner.bridge.Send(new { action = "forward_data", stream = key, data = Convert.ToBase64String(buffer, 0, count) });
                        await ack.WaitAsync(cancel.Token).ConfigureAwait(false);
                    }
                } catch (Exception error) {
                    if (!(error is System.IO.IOException || error is SocketException || error is OperationCanceledException ||
                        error is ObjectDisposedException || error is InvalidOperationException)) throw;
                    Close();
                }
            }

            public void Handle(string kind, Dictionary<string, object> message)
            {
                if (closed != 0) return;
                if (kind == "forward_ready" || (kind == "forward_closed" && message.ContainsKey("error"))) {
                    string issue = kind == "forward_ready" ? null : "远端连接失败，请检查服务是否已启动";
                    if (Entry.LastIssue != issue) { Entry.LastIssue = issue; owner.Notify(); }
                }
                if (kind == "forward_ready") ready.Release();
                else if (kind == "forward_ack") ack.Release();
                else if (kind == "forward_closed") Close();
                else if (kind == "forward_data") Write(Convert.FromBase64String(Convert.ToString(message["data"])));
            }

            async void Write(byte[] data)
            {
                try {
                    await client.GetStream().WriteAsync(data, 0, data.Length, cancel.Token).ConfigureAwait(false);
                    owner.bridge.Send(new { action = "forward_ack", stream = key });
                } catch (Exception error) {
                    if (!(error is System.IO.IOException || error is SocketException || error is OperationCanceledException ||
                        error is ObjectDisposedException || error is InvalidOperationException)) throw;
                    Close();
                }
            }

            public void Close(bool abort = false)
            {
                if (Interlocked.Exchange(ref closed, 1) != 0) return;
                cancel.Cancel();
                if (abort) {
                    // Do not let an idle keep-alive connection hold an explicitly stopped Windows port.
                    try { client.LingerState = new LingerOption(true, 0); } catch (SocketException) { }
                }
                client.Close();
                owner.bridge.Send(new { action = "forward_close", stream = key });
                lock (owner.gate) owner.streams.Remove(key);
            }
        }
    }
}
