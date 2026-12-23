using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.Globalization;
using System.IO;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Security.Cryptography;
using System.Text;
using System.Threading;
using System.Windows.Forms;

namespace AnyVideoBridge
{
    internal static class Program
    {
        private const string Version = "1.4";
        private const int DefaultPort = 8765;
        private const int DiscoveryPort = 8766;
        private const int StreamChunk = 256 * 1024; // 256 KiB chunks for high-throughput Wi-Fi 6
        private const int SocketBuf = 1024 * 1024;   // 1 MiB TCP send/recv buffers

        private static string _pairCode = "";
        private static bool _pairRequired = true;
        private static int _port = DefaultPort;
        private static bool _lanMode = true;
        private static bool _trayMode = false;
        private static string _tunnelUrl = "";
        private static Process _tunnelProc = null;
        private static readonly object CodeLock = new object();
        private static readonly ManualResetEventSlim StopEvent = new ManualResetEventSlim(false);
        private static TcpListener _listener = null;
        private static NotifyIcon _trayIcon = null;
        private static ToolStripMenuItem _codeMenu = null;
        private static ToolStripMenuItem _startupMenu = null;
        private static ToolStripMenuItem _remoteMenu = null;

        private static readonly HashSet<string> VideoExts = new HashSet<string>(StringComparer.OrdinalIgnoreCase)
        {
            ".mkv", ".mp4", ".m4v", ".mov", ".avi", ".webm", ".ts", ".m2ts",
            ".mts", ".flv", ".wmv", ".mpg", ".mpeg", ".3gp", ".ogv", ".vob"
        };

        private static readonly HashSet<string> AudioExts = new HashSet<string>(StringComparer.OrdinalIgnoreCase)
        {
            ".mp3", ".flac", ".m4a", ".aac", ".opus", ".ogg", ".wav", ".wma",
            ".mka", ".ac3", ".eac3", ".ec3", ".alac"
        };

        [STAThread]
        private static int Main(string[] args)
        {
            string host = "0.0.0.0";
            bool installStartup = false;
            bool uninstallStartup = false;
            bool noTray = false;

            for (int i = 0; i < args.Length; i++)
            {
                string a = args[i];
                if (a == "--usb-only") host = "127.0.0.1";
                else if (a == "--host" && i + 1 < args.Length) host = args[++i];
                else if (a == "--port" && i + 1 < args.Length)
                {
                    int p;
                    if (int.TryParse(args[++i], out p) && p > 0 && p <= 65535) _port = p;
                }
                else if (a == "--code" && i + 1 < args.Length) _pairCode = args[++i].Trim();
                else if (a == "--no-pair") _pairRequired = false;
                else if (a == "--tray") _trayMode = true;
                else if (a == "--no-tray") noTray = true;
                else if (a == "--install-startup") installStartup = true;
                else if (a == "--uninstall-startup") uninstallStartup = true;
            }

            if (installStartup)
            {
                InstallStartupShortcut();
                if (!_trayMode)
                {
                    Console.WriteLine("Auto-start at Windows login enabled (System Tray).");
                    return 0;
                }
            }
            if (uninstallStartup)
            {
                RemoveStartupShortcut();
                Console.WriteLine("Auto-start removed.");
                return 0;
            }

            _pairCode = LoadOrCreatePairCode(_pairCode);
            _lanMode = (host == "0.0.0.0");
            IPAddress bindAddr = _lanMode ? IPAddress.Any : IPAddress.Loopback;

            string adb = FindAdb();
            if (adb != null)
            {
                TryStartAdbServer(adb);
                Thread adbThread = new Thread(delegate () { AdbReverseLoop(adb); });
                adbThread.IsBackground = true;
                adbThread.Start();
            }

            if (_lanMode)
            {
                Thread udpThread = new Thread(UdpDiscoveryLoop);
                udpThread.IsBackground = true;
                udpThread.Start();
            }

            _listener = new TcpListener(bindAddr, _port);
            _listener.Server.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.ReuseAddress, true);
            _listener.Server.NoDelay = true;
            _listener.Server.SendBufferSize = SocketBuf;
            _listener.Server.ReceiveBufferSize = SocketBuf;
            try
            {
                _listener.Start(128);
            }
            catch (SocketException ex)
            {
                if (!_trayMode)
                {
                    Console.WriteLine("Could not bind port " + _port + ": " + ex.Message);
                    Console.WriteLine("Another AnyVideo PC Bridge instance is already running.");
                }
                return 1;
            }

            Thread acceptThread = new Thread(AcceptLoop);
            acceptThread.IsBackground = true;
            acceptThread.Start();

            if (!_trayMode)
            {
                try { Console.Title = "AnyVideo PC Bridge v" + Version + " - Code " + _pairCode; } catch { }
                PrintBanner(host);
            }

            if (_trayMode || (!noTray && Environment.UserInteractive))
            {
                if (_trayMode)
                {
                    RunTrayLoop(adb);
                    return 0;
                }
                Thread uiThread = new Thread(delegate () { RunTrayLoop(null); });
                uiThread.SetApartmentState(ApartmentState.STA);
                uiThread.IsBackground = true;
                uiThread.Start();
            }

            Console.CancelKeyPress += delegate (object sender, ConsoleCancelEventArgs e)
            {
                e.Cancel = true;
                ShutdownAll(adb);
            };

            StopEvent.Wait();
            ShutdownAll(adb);
            return 0;
        }

        private static void PrintBanner(string host)
        {
            var lanIps = LocalLanIps();
            var tsIps = TailscaleIps();
            Console.WriteLine("============================================================");
            Console.WriteLine("  AnyVideo PC Bridge v" + Version + " (High-Speed HTTP/1.1 Keep-Alive)");
            Console.WriteLine("  PC Name : " + Environment.MachineName);
            Console.WriteLine("  Bind    : http://" + host + ":" + _port);
            if (_lanMode)
            {
                foreach (string ip in lanIps)
                {
                    string lastOctet = ip.Contains(".") ? ip.Substring(ip.LastIndexOf('.') + 1) : ip;
                    Console.WriteLine("  [Wi-Fi] #" + lastOctet + "  (" + ip + ":" + _port + ")");
                }
                foreach (string tip in tsIps)
                {
                    Console.WriteLine("  [Diff Wi-Fi / Tailscale] " + tip + ":" + _port);
                }
                if (_pairRequired)
                {
                    Console.WriteLine("  [Code]  6-Digit Pairing Code (unlimited tries): " + _pairCode);
                }
            }
            Console.WriteLine("  [USB]   Cable / USB Tethering works with NO USB Debugging over Wi-Fi/Tether.");
            Console.WriteLine("============================================================");
            Console.WriteLine("Running in background tray too. Press Ctrl+C to stop.\n");
        }

        private static void RunTrayLoop(string adbToClean)
        {
            try
            {
                Application.EnableVisualStyles();
                Application.SetCompatibleTextRenderingDefault(false);
                var menu = new ContextMenuStrip();

                var headerItem = new ToolStripMenuItem("AnyVideo PC Bridge v" + Version + " (" + Environment.MachineName + ")");
                headerItem.Enabled = false;
                menu.Items.Add(headerItem);

                _codeMenu = new ToolStripMenuItem(FormatTraySummary());
                _codeMenu.Click += delegate
                {
                    try { Clipboard.SetText(_pairCode); } catch { }
                    ShowBalloon("Copied Pairing Code", FormatTraySummary());
                };
                menu.Items.Add(_codeMenu);

                var newCodeItem = new ToolStripMenuItem("Generate New Pairing Code");
                newCodeItem.Click += delegate
                {
                    lock (CodeLock)
                    {
                        _pairCode = GenerateRandom6Code();
                        SavePairCode(_pairCode);
                    }
                    if (_codeMenu != null) _codeMenu.Text = FormatTraySummary();
                    if (_trayIcon != null) _trayIcon.Text = "AnyVideo Bridge • Code " + _pairCode;
                    ShowBalloon("New Pairing Code", FormatTraySummary());
                };
                menu.Items.Add(newCodeItem);

                menu.Items.Add(new ToolStripSeparator());

                _startupMenu = new ToolStripMenuItem(IsStartupEnabled() ? "Auto-Start at Windows Login (ON)" : "Enable Auto-Start at Windows Login");
                _startupMenu.Click += delegate
                {
                    if (IsStartupEnabled())
                    {
                        RemoveStartupShortcut();
                        _startupMenu.Text = "Enable Auto-Start at Windows Login";
                        ShowBalloon("AnyVideo Auto-Start", "Disabled auto-start on Windows sign-in.");
                    }
                    else
                    {
                        InstallStartupShortcut();
                        _startupMenu.Text = "Auto-Start at Windows Login (ON)";
                        ShowBalloon("AnyVideo Auto-Start", "Enabled! AnyVideo Bridge will run quietly whenever Windows starts.");
                    }
                };
                menu.Items.Add(_startupMenu);

                _remoteMenu = new ToolStripMenuItem("Different Wi-Fi / Remote Access...");
                _remoteMenu.Click += delegate { HandleRemoteTunnelClick(); };
                menu.Items.Add(_remoteMenu);

                menu.Items.Add(new ToolStripSeparator());

                var exitItem = new ToolStripMenuItem("Exit Bridge");
                exitItem.Click += delegate
                {
                    ShutdownAll(adbToClean);
                    Application.ExitThread();
                };
                menu.Items.Add(exitItem);

                _trayIcon = new NotifyIcon();
                _trayIcon.Icon = CreateTrayIcon();
                _trayIcon.Text = "AnyVideo Bridge • Code " + _pairCode;
                _trayIcon.ContextMenuStrip = menu;
                _trayIcon.Visible = true;
                _trayIcon.DoubleClick += delegate
                {
                    ShowBalloon("AnyVideo PC Bridge Online", FormatTraySummary());
                };

                Application.Run();
            }
            catch { }
        }

        private static string FormatTraySummary()
        {
            var ips = LocalLanIps();
            string q = ips.Count > 0 && ips[0].Contains(".") ? ("#" + ips[0].Substring(ips[0].LastIndexOf('.') + 1) + " • ") : "";
            string rem = string.IsNullOrEmpty(_tunnelUrl) ? "" : (" | Remote ready");
            return q + "Code: " + _pairCode + rem;
        }

        private static void ShowBalloon(string title, string text)
        {
            try
            {
                if (_trayIcon != null) _trayIcon.ShowBalloonTip(3500, title, text, ToolTipIcon.Info);
            }
            catch { }
        }

        private static Icon CreateTrayIcon()
        {
            try
            {
                using (var bmp = new Bitmap(32, 32))
                using (var g = Graphics.FromImage(bmp))
                {
                    g.SmoothingMode = SmoothingMode.AntiAlias;
                    using (var bg = new SolidBrush(Color.FromArgb(20, 23, 32)))
                        g.FillEllipse(bg, 1, 1, 30, 30);
                    using (var pen = new Pen(Color.FromArgb(255, 179, 0), 2.5f))
                        g.DrawEllipse(pen, 2, 2, 28, 28);
                    using (var play = new SolidBrush(Color.FromArgb(255, 179, 0)))
                        g.FillPolygon(play, new Point[] { new Point(12, 9), new Point(23, 16), new Point(12, 23) });
                    return Icon.FromHandle(bmp.GetHicon());
                }
            }
            catch
            {
                return SystemIcons.Application;
            }
        }

        private static void HandleRemoteTunnelClick()
        {
            var tsIps = TailscaleIps();
            if (tsIps.Count > 0)
            {
                string addr = tsIps[0] + ":" + _port;
                try { Clipboard.SetText(addr); } catch { }
                MessageBox.Show(
                    "Tailscale detected!\n\nOn any other Wi-Fi or 5G (with Tailscale app active on phone), enter in AnyVideo:\n\n"
                    + addr + "\nPairing Code: " + _pairCode + "\n\n(Address copied to clipboard)",
                    "AnyVideo Different Wi-Fi (Tailscale)",
                    MessageBoxButtons.OK, MessageBoxIcon.Information
                );
                return;
            }

            if (!string.IsNullOrEmpty(_tunnelUrl))
            {
                try { Clipboard.SetText(_tunnelUrl); } catch { }
                MessageBox.Show(
                    "Remote Cloudflare Tunnel is ACTIVE:\n\n" + _tunnelUrl + "\nPairing Code: " + _pairCode + "\n\n(Copied to clipboard)",
                    "AnyVideo Remote Tunnel",
                    MessageBoxButtons.OK, MessageBoxIcon.Information
                );
                return;
            }

            string cf = FindExe("cloudflared.exe");
            if (cf != null)
            {
                try
                {
                    var psi = new ProcessStartInfo(cf, "tunnel --url http://127.0.0.1:" + _port + " --no-autoupdate");
                    psi.CreateNoWindow = true;
                    psi.UseShellExecute = false;
                    psi.RedirectStandardError = true;
                    psi.RedirectStandardOutput = true;
                    _tunnelProc = Process.Start(psi);
                    if (_tunnelProc != null)
                    {
                        ThreadPool.QueueUserWorkItem(delegate
                        {
                            try
                            {
                                string line;
                                while ((line = _tunnelProc.StandardError.ReadLine()) != null)
                                {
                                    int idx = line.IndexOf("https://", StringComparison.OrdinalIgnoreCase);
                                    if (idx >= 0 && line.IndexOf("trycloudflare.com", idx, StringComparison.OrdinalIgnoreCase) > 0)
                                    {
                                        int end = idx;
                                        while (end < line.Length && !char.IsWhiteSpace(line[end])) end++;
                                        _tunnelUrl = line.Substring(idx, end - idx).Trim();
                                        if (_codeMenu != null) _codeMenu.Text = FormatTraySummary();
                                        ShowBalloon("Remote Link Ready!", _tunnelUrl + " (Code " + _pairCode + ")");
                                        break;
                                    }
                                }
                            }
                            catch { }
                        });
                    }
                    ShowBalloon("Starting Remote Tunnel", "Waiting for Cloudflare quick URL...");
                    return;
                }
                catch { }
            }

            MessageBox.Show(
                "To stream when phone and PC are on DIFFERENT Wi-Fi networks or Mobile Data:\n\n"
                + "Option 1 (Best speed, private): Install free Tailscale on both PC & phone — then enter your PC's 100.x.y.z IP + Pairing Code " + _pairCode + ".\n\n"
                + "Option 2 (Instant link): Place cloudflared.exe in this folder and click this option again.",
                "AnyVideo — Different Wi-Fi Setup",
                MessageBoxButtons.OK, MessageBoxIcon.Information
            );
        }

        private static string StartupShortcutPath()
        {
            return Path.Combine(
                Environment.GetFolderPath(Environment.SpecialFolder.Startup),
                "AnyVideo-PC-Bridge.lnk"
            );
        }

        private static bool IsStartupEnabled()
        {
            return File.Exists(StartupShortcutPath());
        }

        private static void InstallStartupShortcut()
        {
            try
            {
                string oldLnk = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.Startup), "NordPlayer-PC-Bridge.lnk");
                if (File.Exists(oldLnk)) File.Delete(oldLnk);
                string lnk = StartupShortcutPath();
                string exe = Application.ExecutablePath;
                string dir = Path.GetDirectoryName(exe) ?? "";
                string ps = "$s=(New-Object -ComObject WScript.Shell).CreateShortcut('" + lnk.Replace("'", "''") + "');"
                    + "$s.TargetPath='" + exe.Replace("'", "''") + "';"
                    + "$s.Arguments='--host 0.0.0.0 --tray';"
                    + "$s.WorkingDirectory='" + dir.Replace("'", "''") + "';"
                    + "$s.WindowStyle=7;$s.Save()";
                var psi = new ProcessStartInfo("powershell.exe", "-NoProfile -ExecutionPolicy Bypass -Command \"" + ps + "\"");
                psi.CreateNoWindow = true;
                psi.UseShellExecute = false;
                using (var p = Process.Start(psi))
                {
                    if (p != null) p.WaitForExit(5000);
                }
            }
            catch { }
        }

        private static void RemoveStartupShortcut()
        {
            try
            {
                string lnk = StartupShortcutPath();
                if (File.Exists(lnk)) File.Delete(lnk);
            }
            catch { }
        }

        private static string LoadOrCreatePairCode(string explicitCode)
        {
            if (!string.IsNullOrEmpty(explicitCode)) return explicitCode;
            try
            {
                string dir = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), "AnyVideo");
                Directory.CreateDirectory(dir);
                string path = Path.Combine(dir, "bridge_code.txt");
                if (File.Exists(path))
                {
                    string saved = File.ReadAllText(path).Trim();
                    if (saved.Length == 6) return saved;
                }
                string created = GenerateRandom6Code();
                File.WriteAllText(path, created);
                return created;
            }
            catch
            {
                return GenerateRandom6Code();
            }
        }

        private static void SavePairCode(string code)
        {
            try
            {
                string dir = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), "AnyVideo");
                Directory.CreateDirectory(dir);
                File.WriteAllText(Path.Combine(dir, "bridge_code.txt"), code);
            }
            catch { }
        }

        private static string GenerateRandom6Code()
        {
            byte[] bytes = new byte[4];
            using (var rng = RandomNumberGenerator.Create()) rng.GetBytes(bytes);
            uint num = BitConverter.ToUInt32(bytes, 0) % 1000000u;
            return num.ToString("D6", CultureInfo.InvariantCulture);
        }

        private static void AcceptLoop()
        {
            while (!StopEvent.IsSet)
            {
                TcpClient client;
                try
                {
                    client = _listener.AcceptTcpClient();
                }
                catch { break; }
                ThreadPool.QueueUserWorkItem(delegate (object state) { HandleClient((TcpClient)state); }, client);
            }
        }

        private static void ShutdownAll(string adb)
        {
            StopEvent.Set();
            try { if (_listener != null) _listener.Stop(); } catch { }
            try { if (_tunnelProc != null && !_tunnelProc.HasExited) _tunnelProc.Kill(); } catch { }
            try { if (_trayIcon != null) { _trayIcon.Visible = false; _trayIcon.Dispose(); } } catch { }
            if (adb != null) RemoveAdbReverse(adb);
        }

        private static void HandleClient(TcpClient client)
        {
            using (client)
            {
                try
                {
                    client.NoDelay = true;
                    client.ReceiveTimeout = 30000;
                    client.SendTimeout = 60000;
                    client.SendBufferSize = SocketBuf;
                    client.ReceiveBufferSize = SocketBuf;
                    var remoteEp = client.Client.RemoteEndPoint as IPEndPoint;
                    string remoteIp = remoteEp != null ? remoteEp.Address.ToString() : "";
                    NetworkStream net = client.GetStream();

                    // HTTP/1.1 Keep-Alive loop eliminates TCP slow-start across chunked streams and folder opens
                    while (!StopEvent.IsSet)
                    {
                        string reqLine = ReadLineAscii(net, 16384);
                        if (string.IsNullOrEmpty(reqLine)) break;
                        string[] parts = reqLine.Split(' ');
                        if (parts.Length < 2) break;
                        string method = parts[0].ToUpperInvariant();
                        string rawTarget = parts[1];
                        string proto = parts.Length >= 3 ? parts[2].ToUpperInvariant() : "HTTP/1.1";

                        var headers = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
                        while (true)
                        {
                            string hline = ReadLineAscii(net, 16384);
                            if (hline == null || hline.Length == 0) break;
                            int col = hline.IndexOf(':');
                            if (col > 0) headers[hline.Substring(0, col).Trim()] = hline.Substring(col + 1).Trim();
                        }

                        string connHdr;
                        headers.TryGetValue("Connection", out connHdr);
                        bool keepAlive = proto != "HTTP/1.0" &&
                            !string.Equals((connHdr ?? "").Trim(), "close", StringComparison.OrdinalIgnoreCase);

                        string route;
                        Dictionary<string, string> qs;
                        ParseTarget(rawTarget, out route, out qs);

                        bool isLoopback = IsLoopbackIp(remoteIp);
                        bool authorized = IsAuthorized(isLoopback, headers, qs);
                        bool streamClean = true;

                        if (method == "HEAD")
                        {
                            if (route == "/api/file")
                            {
                                if (!authorized) { SendEmptyStatus(net, 401, "Unauthorized", keepAlive); }
                                else { string p; qs.TryGetValue("path", out p); streamClean = SendFile(net, p ?? "", headers, true, keepAlive); }
                            }
                            else
                            {
                                SendJson(net, 404, "{\"error\":\"Not found\"}", keepAlive);
                            }
                        }
                        else if (method == "GET")
                        {
                            if (route == "/api/ping")
                            {
                                bool pairNeeded = _pairRequired && !isLoopback;
                                string json = "{"
                                    + "\"ok\":true,"
                                    + "\"host\":" + JsonStr(Environment.MachineName) + ","
                                    + "\"platform\":\"win32\","
                                    + "\"version\":" + JsonStr(Version) + ","
                                    + "\"pairRequired\":" + (pairNeeded ? "true" : "false") + ","
                                    + "\"authenticated\":" + (authorized ? "true" : "false") + ","
                                    + "\"remoteUrl\":" + JsonStr(_tunnelUrl)
                                    + "}";
                                SendJson(net, 200, json, keepAlive);
                            }
                            else if (route == "/api/roots")
                            {
                                if (!authorized) SendJson(net, 401, "{\"error\":\"Pairing code required\"}", keepAlive);
                                else SendJson(net, 200, BuildRootsJson(), keepAlive);
                            }
                            else if (route == "/api/list")
                            {
                                if (!authorized) SendJson(net, 401, "{\"error\":\"Pairing code required\"}", keepAlive);
                                else { string p; qs.TryGetValue("path", out p); HandleList(net, p ?? "", keepAlive); }
                            }
                            else if (route == "/api/file")
                            {
                                if (!authorized) SendJson(net, 401, "{\"error\":\"Pairing code required\"}", keepAlive);
                                else { string p; qs.TryGetValue("path", out p); streamClean = SendFile(net, p ?? "", headers, false, keepAlive); }
                            }
                            else if (route == "/api/speedtest")
                            {
                                if (!authorized) SendJson(net, 401, "{\"error\":\"Pairing code required\"}", keepAlive);
                                else { string mbStr; qs.TryGetValue("mb", out mbStr); streamClean = SendSpeedTest(net, mbStr, keepAlive); }
                            }
                            else
                            {
                                SendJson(net, 404, "{\"error\":\"Unknown route\"}", keepAlive);
                            }
                        }
                        else if (method == "PUT" || method == "POST")
                        {
                            if (route == "/api/pair" && method == "POST")
                            {
                                byte[] bodyBytes = ReadBody(net, headers);
                                string code = ExtractJsonString(Encoding.UTF8.GetString(bodyBytes), "code").Trim();
                                string expected;
                                lock (CodeLock) expected = _pairCode;
                                if (!_pairRequired || string.IsNullOrEmpty(expected) || FixedTimeEquals(code, expected))
                                {
                                    SendJson(net, 200, "{\"ok\":true,\"host\":" + JsonStr(Environment.MachineName) + "}", keepAlive);
                                }
                                else
                                {
                                    SendJson(net, 403, "{\"ok\":false,\"error\":\"Wrong pairing code\"}", keepAlive);
                                }
                            }
                            else if (!authorized)
                            {
                                DrainBody(net, headers);
                                SendJson(net, 401, "{\"error\":\"Pairing code required\"}", keepAlive);
                            }
                            else if (route == "/api/upload")
                            {
                                HandleUpload(net, qs, headers, keepAlive);
                            }
                            else if (method == "POST")
                            {
                                byte[] bodyBytes = ReadBody(net, headers);
                                string bodyStr = Encoding.UTF8.GetString(bodyBytes);
                                if (route == "/api/mkdir")
                                {
                                    string parent = ExtractJsonString(bodyStr, "path");
                                    string name = Path.GetFileName(ExtractJsonString(bodyStr, "name").Trim());
                                    if (string.IsNullOrEmpty(parent) || !Directory.Exists(parent) || string.IsNullOrEmpty(name))
                                    {
                                        SendJson(net, 400, "{\"error\":\"Invalid folder path or name\"}", keepAlive);
                                    }
                                    else
                                    {
                                        string dest = Path.Combine(parent, name);
                                        Directory.CreateDirectory(dest);
                                        SendJson(net, 200, "{\"ok\":true,\"path\":" + JsonStr(dest) + "}", keepAlive);
                                    }
                                }
                                else if (route == "/api/rename")
                                {
                                    string target = ExtractJsonString(bodyStr, "path");
                                    string newName = Path.GetFileName(ExtractJsonString(bodyStr, "newName").Trim());
                                    if (string.IsNullOrEmpty(target) || (!File.Exists(target) && !Directory.Exists(target)) || string.IsNullOrEmpty(newName))
                                    {
                                        SendJson(net, 400, "{\"error\":\"Invalid path or new name\"}", keepAlive);
                                    }
                                    else
                                    {
                                        string parentDir = Path.GetDirectoryName(target) ?? "";
                                        string dest = Path.Combine(parentDir, newName);
                                        if (Directory.Exists(target)) Directory.Move(target, dest);
                                        else File.Move(target, dest);
                                        SendJson(net, 200, "{\"ok\":true,\"path\":" + JsonStr(dest) + "}", keepAlive);
                                    }
                                }
                                else
                                {
                                    SendJson(net, 404, "{\"error\":\"Unknown route\"}", keepAlive);
                                }
                            }
                            else
                            {
                                SendJson(net, 404, "{\"error\":\"Unknown route\"}", keepAlive);
                            }
                        }
                        else if (method == "DELETE")
                        {
                            if (route != "/api/delete") SendJson(net, 404, "{\"error\":\"Unknown route\"}", keepAlive);
                            else if (!authorized) SendJson(net, 401, "{\"error\":\"Pairing code required\"}", keepAlive);
                            else
                            {
                                string target; qs.TryGetValue("path", out target);
                                target = target ?? "";
                                if (string.IsNullOrEmpty(target) || (!File.Exists(target) && !Directory.Exists(target)))
                                    SendJson(net, 404, "{\"error\":\"Item not found\"}", keepAlive);
                                else if (!IsSafeDeleteTarget(target))
                                    SendJson(net, 403, "{\"error\":\"Refusing to delete a protected root folder\"}", keepAlive);
                                else
                                {
                                    if (Directory.Exists(target)) Directory.Delete(target, true);
                                    else File.Delete(target);
                                    SendJson(net, 200, "{\"ok\":true}", keepAlive);
                                }
                            }
                        }
                        else
                        {
                            SendJson(net, 405, "{\"error\":\"Method not allowed\"}", keepAlive);
                        }

                        if (!keepAlive || !streamClean) break;
                    }
                }
                catch { }
            }
        }

        private static bool IsLoopbackIp(string ip)
        {
            return ip == "127.0.0.1" || ip == "::1" || ip == "::ffff:127.0.0.1";
        }

        private static bool IsAuthorized(bool isLoopback, Dictionary<string, string> headers, Dictionary<string, string> qs)
        {
            string expected;
            lock (CodeLock) expected = _pairCode;
            if (!_pairRequired || isLoopback || string.IsNullOrEmpty(expected)) return true;
            string hdr;
            if (headers.TryGetValue("X-AnyVideo-Code", out hdr) && FixedTimeEquals(hdr.Trim(), expected)) return true;
            string qcode;
            if (qs.TryGetValue("code", out qcode) && FixedTimeEquals(qcode.Trim(), expected)) return true;
            return false;
        }

        private static bool FixedTimeEquals(string a, string b)
        {
            if (a == null || b == null || a.Length != b.Length) return false;
            int diff = 0;
            for (int i = 0; i < a.Length; i++) diff |= a[i] ^ b[i];
            return diff == 0;
        }

        private static string ReadLineAscii(NetworkStream net, int maxBytes)
        {
            var ms = new MemoryStream(256);
            int prev = -1;
            while (ms.Length < maxBytes)
            {
                int b = net.ReadByte();
                if (b < 0)
                {
                    if (ms.Length == 0) return null;
                    break;
                }
                if (b == '\n') break;
                if (prev == '\r') ms.WriteByte((byte)'\r');
                if (b != '\r') ms.WriteByte((byte)b);
                prev = b;
            }
            return Encoding.ASCII.GetString(ms.ToArray());
        }

        private static void DrainBody(NetworkStream net, Dictionary<string, string> headers)
        {
            string cl;
            long len = 0;
            if (!headers.TryGetValue("Content-Length", out cl) || !long.TryParse(cl, out len) || len <= 0) return;
            if (len > 4 * 1024 * 1024) return;
            byte[] buf = new byte[8192];
            long rem = len;
            while (rem > 0)
            {
                int n = net.Read(buf, 0, (int)Math.Min(buf.Length, rem));
                if (n <= 0) break;
                rem -= n;
            }
        }

        private static byte[] ReadBody(NetworkStream net, Dictionary<string, string> headers)
        {
            string cl;
            long len = 0;
            if (headers.TryGetValue("Content-Length", out cl)) long.TryParse(cl, out len);
            if (len <= 0 || len > 1024 * 1024) return new byte[0];
            byte[] buf = new byte[(int)len];
            int off = 0;
            while (off < buf.Length)
            {
                int n = net.Read(buf, off, buf.Length - off);
                if (n <= 0) break;
                off += n;
            }
            return buf;
        }

        private static void ParseTarget(string rawTarget, out string route, out Dictionary<string, string> qs)
        {
            qs = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
            int qIdx = rawTarget.IndexOf('?');
            if (qIdx < 0)
            {
                route = Uri.UnescapeDataString(rawTarget);
                return;
            }
            route = Uri.UnescapeDataString(rawTarget.Substring(0, qIdx));
            string query = rawTarget.Substring(qIdx + 1);
            foreach (string pair in query.Split('&'))
            {
                if (string.IsNullOrEmpty(pair)) continue;
                int eq = pair.IndexOf('=');
                if (eq < 0) qs[DecodeQueryPart(pair)] = "";
                else qs[DecodeQueryPart(pair.Substring(0, eq))] = DecodeQueryPart(pair.Substring(eq + 1));
            }
        }

        private static string DecodeQueryPart(string s)
        {
            return Uri.UnescapeDataString(s.Replace('+', ' '));
        }

        private static void SendEmptyStatus(NetworkStream net, int status, string reason, bool keepAlive)
        {
            byte[] hdr = Encoding.ASCII.GetBytes(
                "HTTP/1.1 " + status + " " + reason + "\r\nConnection: " + (keepAlive ? "keep-alive" : "close") + "\r\nContent-Length: 0\r\n\r\n"
            );
            net.Write(hdr, 0, hdr.Length);
        }

        private static void SendJson(NetworkStream net, int status, string json, bool keepAlive)
        {
            byte[] data = Encoding.UTF8.GetBytes(json);
            string reason = status == 200 ? "OK" : (status == 401 ? "Unauthorized" : (status == 403 ? "Forbidden" : (status == 404 ? "Not Found" : "Error")));
            string hdr = "HTTP/1.1 " + status + " " + reason + "\r\n"
                + "Content-Type: application/json; charset=utf-8\r\n"
                + "Content-Length: " + data.Length + "\r\n"
                + "Cache-Control: no-store\r\n"
                + "Connection: " + (keepAlive ? "keep-alive" : "close") + "\r\n\r\n";
            byte[] hBytes = Encoding.ASCII.GetBytes(hdr);
            net.Write(hBytes, 0, hBytes.Length);
            net.Write(data, 0, data.Length);
            net.Flush();
        }

        private static bool SendSpeedTest(NetworkStream net, string mbStr, bool keepAlive)
        {
            int mb = 32;
            int parsed;
            if (!string.IsNullOrEmpty(mbStr) && int.TryParse(mbStr, out parsed))
                mb = Math.Max(1, Math.Min(256, parsed));
            long total = (long)mb * 1024L * 1024L;
            string hdr = "HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\nContent-Length: " + total
                + "\r\nCache-Control: no-store\r\nConnection: " + (keepAlive ? "keep-alive" : "close") + "\r\n\r\n";
            byte[] hBytes = Encoding.ASCII.GetBytes(hdr);
            net.Write(hBytes, 0, hBytes.Length);
            byte[] buf = new byte[StreamChunk];
            long rem = total;
            try
            {
                while (rem > 0)
                {
                    int n = (int)Math.Min(buf.Length, rem);
                    net.Write(buf, 0, n);
                    rem -= n;
                }
                net.Flush();
                return true;
            }
            catch { return false; }
        }

        private static string BuildRootsJson()
        {
            string home = Environment.GetFolderPath(Environment.SpecialFolder.UserProfile);
            string[] names = new string[] { "Downloads", "Videos", "Desktop", "Documents", "Music", "Pictures" };
            var sc = new StringBuilder("[");
            bool first = true;
            foreach (string label in names)
            {
                string p = Path.Combine(home, label);
                if (Directory.Exists(p))
                {
                    if (!first) sc.Append(',');
                    first = false;
                    sc.Append("{\"name\":").Append(JsonStr(label))
                      .Append(",\"path\":").Append(JsonStr(p))
                      .Append(",\"kind\":\"shortcut\"}");
                }
            }
            sc.Append(']');

            var dr = new StringBuilder("[");
            first = true;
            foreach (DriveInfo di in DriveInfo.GetDrives())
            {
                try
                {
                    if (!di.IsReady) continue;
                    string letter = di.Name.TrimEnd('\\', ':');
                    if (!first) dr.Append(',');
                    first = false;
                    dr.Append("{\"name\":").Append(JsonStr("Local Disk (" + letter + ":)"))
                      .Append(",\"path\":").Append(JsonStr(di.RootDirectory.FullName))
                      .Append(",\"free\":").Append(di.AvailableFreeSpace)
                      .Append(",\"total\":").Append(di.TotalSize)
                      .Append(",\"kind\":\"drive\"}");
                }
                catch { }
            }
            dr.Append(']');

            return "{\"host\":" + JsonStr(Environment.MachineName)
                + ",\"shortcuts\":" + sc
                + ",\"drives\":" + dr + "}";
        }

        private static void HandleList(NetworkStream net, string target, bool keepAlive)
        {
            if (string.IsNullOrEmpty(target) || !Directory.Exists(target))
            {
                SendJson(net, 404, "{\"error\":\"Folder not found\"}", keepAlive);
                return;
            }
            var items = new List<EntryMeta>();
            var di = new DirectoryInfo(target);
            foreach (FileSystemInfo fsi in di.EnumerateFileSystemInfos())
            {
                try
                {
                    bool isDir = (fsi.Attributes & FileAttributes.Directory) != 0;
                    string name = fsi.Name;
                    if (isDir && name.StartsWith("$", StringComparison.Ordinal)) continue;
                    long size = 0;
                    if (!isDir) size = ((FileInfo)fsi).Length;
                    long mtime = new DateTimeOffset(fsi.LastWriteTimeUtc).ToUnixTimeMilliseconds();
                    string ext = Path.GetExtension(name);
                    items.Add(new EntryMeta
                    {
                        Name = name,
                        FullPath = fsi.FullName,
                        IsDir = isDir,
                        Size = size,
                        Mtime = mtime,
                        IsVideo = !isDir && VideoExts.Contains(ext),
                        IsAudio = !isDir && AudioExts.Contains(ext),
                        Mime = GuessMime(ext)
                    });
                }
                catch { }
            }
            items.Sort(delegate (EntryMeta a, EntryMeta b)
            {
                if (a.IsDir != b.IsDir) return a.IsDir ? -1 : 1;
                return string.Compare(a.Name, b.Name, StringComparison.OrdinalIgnoreCase);
            });

            string fullTarget = Path.GetFullPath(target);
            string trimmed = fullTarget.TrimEnd('\\', '/');
            string parent = "";
            if (trimmed.Length > 2)
            {
                string p = Path.GetDirectoryName(trimmed) ?? "";
                if (p.Length == 2 && p[1] == ':') p += "\\";
                parent = p;
            }

            var sb = new StringBuilder();
            sb.Append("{\"path\":").Append(JsonStr(fullTarget))
              .Append(",\"parent\":").Append(JsonStr(parent))
              .Append(",\"entries\":[");
            for (int i = 0; i < items.Count; i++)
            {
                if (i > 0) sb.Append(',');
                EntryMeta e = items[i];
                sb.Append("{\"name\":").Append(JsonStr(e.Name))
                  .Append(",\"path\":").Append(JsonStr(e.FullPath))
                  .Append(",\"isDir\":").Append(e.IsDir ? "true" : "false")
                  .Append(",\"size\":").Append(e.Size)
                  .Append(",\"mtime\":").Append(e.Mtime)
                  .Append(",\"isVideo\":").Append(e.IsVideo ? "true" : "false")
                  .Append(",\"isAudio\":").Append(e.IsAudio ? "true" : "false")
                  .Append(",\"mime\":").Append(JsonStr(e.Mime))
                  .Append('}');
            }
            sb.Append("]}");
            SendJson(net, 200, sb.ToString(), keepAlive);
        }

        private static bool SendFile(NetworkStream net, string path, Dictionary<string, string> headers, bool headOnly, bool keepAlive)
        {
            if (string.IsNullOrEmpty(path) || !File.Exists(path))
            {
                SendJson(net, 404, "{\"error\":\"File not found\"}", keepAlive);
                return true;
            }
            var fi = new FileInfo(path);
            long size = fi.Length;
            long start = 0;
            long end = size - 1;
            int status = 200;

            string rangeHdr;
            if (headers.TryGetValue("Range", out rangeHdr) && rangeHdr.StartsWith("bytes=", StringComparison.OrdinalIgnoreCase))
            {
                string spec = rangeHdr.Substring(6).Split(',')[0].Trim();
                int dash = spec.IndexOf('-');
                if (dash < 0) { SendRange416(net, size, keepAlive); return true; }
                string s0 = spec.Substring(0, dash).Trim();
                string s1 = spec.Substring(dash + 1).Trim();
                long p0, p1;
                if (s0.Length > 0)
                {
                    if (!long.TryParse(s0, out p0)) { SendRange416(net, size, keepAlive); return true; }
                    start = p0;
                    if (s1.Length > 0)
                    {
                        if (!long.TryParse(s1, out p1)) { SendRange416(net, size, keepAlive); return true; }
                        end = p1;
                    }
                    else end = size - 1;
                }
                else
                {
                    if (!long.TryParse(s1, out p1)) { SendRange416(net, size, keepAlive); return true; }
                    start = Math.Max(0, size - p1);
                    end = size - 1;
                }
                if (start < 0 || start >= size || end < start) { SendRange416(net, size, keepAlive); return true; }
                if (end >= size) end = size - 1;
                status = 206;
            }

            long length = Math.Max(0L, end - start + 1L);
            string mime = GuessMime(Path.GetExtension(path));
            string safeName = Path.GetFileName(path).Replace('"', '_');
            var hdr = new StringBuilder();
            hdr.Append("HTTP/1.1 ").Append(status).Append(status == 206 ? " Partial Content" : " OK").Append("\r\n");
            hdr.Append("Connection: ").Append(keepAlive ? "keep-alive" : "close").Append("\r\n");
            hdr.Append("Content-Type: ").Append(mime).Append("\r\n");
            hdr.Append("Accept-Ranges: bytes\r\n");
            hdr.Append("Content-Length: ").Append(length).Append("\r\n");
            if (status == 206)
                hdr.Append("Content-Range: bytes ").Append(start).Append('-').Append(end).Append('/').Append(size).Append("\r\n");
            hdr.Append("Content-Disposition: inline; filename=\"").Append(safeName).Append("\"\r\n\r\n");

            byte[] hBytes = Encoding.UTF8.GetBytes(hdr.ToString());
            net.Write(hBytes, 0, hBytes.Length);
            if (headOnly || length == 0)
            {
                net.Flush();
                return true;
            }

            byte[] buf = new byte[StreamChunk];
            try
            {
                using (var fs = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.ReadWrite, StreamChunk, FileOptions.SequentialScan))
                {
                    fs.Seek(start, SeekOrigin.Begin);
                    long remaining = length;
                    while (remaining > 0)
                    {
                        int n = fs.Read(buf, 0, (int)Math.Min(buf.Length, remaining));
                        if (n <= 0) break;
                        net.Write(buf, 0, n);
                        remaining -= n;
                    }
                    net.Flush();
                    return remaining == 0;
                }
            }
            catch { return false; }
        }

        private static void SendRange416(NetworkStream net, long size, bool keepAlive)
        {
            byte[] h = Encoding.ASCII.GetBytes(
                "HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */" + size
                + "\r\nConnection: " + (keepAlive ? "keep-alive" : "close") + "\r\nContent-Length: 0\r\n\r\n"
            );
            net.Write(h, 0, h.Length);
        }

        private static void HandleUpload(NetworkStream net, Dictionary<string, string> qs, Dictionary<string, string> headers, bool keepAlive)
        {
            string folder; qs.TryGetValue("path", out folder);
            string rawName; qs.TryGetValue("name", out rawName);
            string name = Path.GetFileName((rawName ?? "").Trim());
            if (string.IsNullOrEmpty(folder) || !Directory.Exists(folder))
            {
                DrainBody(net, headers);
                SendJson(net, 404, "{\"error\":\"Target folder not found\"}", keepAlive);
                return;
            }
            if (string.IsNullOrEmpty(name))
            {
                DrainBody(net, headers);
                SendJson(net, 400, "{\"error\":\"Missing file name\"}", keepAlive);
                return;
            }
            string ow; qs.TryGetValue("overwrite", out ow);
            string dest = Path.Combine(folder, name);
            if (ow != "1" && File.Exists(dest))
            {
                string stem = Path.GetFileNameWithoutExtension(name);
                string ext = Path.GetExtension(name);
                int idx = 1;
                while (File.Exists(Path.Combine(folder, stem + " (" + idx + ")" + ext))) idx++;
                dest = Path.Combine(folder, stem + " (" + idx + ")" + ext);
            }
            string clStr;
            long remaining;
            if (!headers.TryGetValue("Content-Length", out clStr) || !long.TryParse(clStr, out remaining) || remaining < 0)
            {
                SendJson(net, 411, "{\"error\":\"Content-Length required\"}", false);
                return;
            }
            string tmp = dest + ".nordtmp";
            long written = 0;
            byte[] buf = new byte[StreamChunk];
            try
            {
                using (var fs = new FileStream(tmp, FileMode.Create, FileAccess.Write, FileShare.None, StreamChunk))
                {
                    while (remaining > 0)
                    {
                        int n = net.Read(buf, 0, (int)Math.Min(buf.Length, remaining));
                        if (n <= 0) throw new IOException("Upload interrupted");
                        fs.Write(buf, 0, n);
                        remaining -= n;
                        written += n;
                    }
                }
                if (File.Exists(dest)) File.Delete(dest);
                File.Move(tmp, dest);
                SendJson(net, 200, "{\"ok\":true,\"path\":" + JsonStr(dest) + ",\"name\":" + JsonStr(Path.GetFileName(dest)) + ",\"size\":" + written + "}", keepAlive);
            }
            catch (Exception ex)
            {
                try { if (File.Exists(tmp)) File.Delete(tmp); } catch { }
                SendJson(net, 500, "{\"error\":" + JsonStr(ex.Message) + "}", false);
            }
        }

        private static bool IsSafeDeleteTarget(string target)
        {
            string full = Path.GetFullPath(target).TrimEnd('\\', '/');
            string home = Path.GetFullPath(Environment.GetFolderPath(Environment.SpecialFolder.UserProfile)).TrimEnd('\\', '/');
            if (string.Equals(full, home, StringComparison.OrdinalIgnoreCase)) return false;
            if (full.Length <= 2 && full.EndsWith(":", StringComparison.Ordinal)) return false;
            return true;
        }

        private static string GuessMime(string ext)
        {
            switch ((ext ?? "").ToLowerInvariant())
            {
                case ".mkv": return "video/x-matroska";
                case ".mp4": case ".m4v": return "video/mp4";
                case ".mov": return "video/quicktime";
                case ".avi": return "video/x-msvideo";
                case ".webm": return "video/webm";
                case ".ts": case ".m2ts": case ".mts": return "video/mp2t";
                case ".mka": return "audio/x-matroska";
                case ".flac": return "audio/flac";
                case ".mp3": return "audio/mpeg";
                case ".m4a": case ".aac": return "audio/mp4";
                case ".opus": return "audio/opus";
                case ".ogg": return "audio/ogg";
                case ".wav": return "audio/wav";
                case ".ac3": return "audio/ac3";
                case ".eac3": case ".ec3": return "audio/eac3";
                case ".srt": return "application/x-subrip";
                case ".ass": case ".ssa": return "text/x-ssa";
                default: return "application/octet-stream";
            }
        }

        private static string ExtractJsonString(string json, string key)
        {
            string pattern = "\"" + key + "\"";
            int idx = json.IndexOf(pattern, StringComparison.Ordinal);
            if (idx < 0) return "";
            int col = json.IndexOf(':', idx + pattern.Length);
            if (col < 0) return "";
            int i = col + 1;
            while (i < json.Length && char.IsWhiteSpace(json[i])) i++;
            if (i >= json.Length || json[i] != '"') return "";
            i++;
            var sb = new StringBuilder();
            while (i < json.Length)
            {
                char c = json[i++];
                if (c == '"') break;
                if (c == '\\' && i < json.Length)
                {
                    char esc = json[i++];
                    switch (esc)
                    {
                        case '"': sb.Append('"'); break;
                        case '\\': sb.Append('\\'); break;
                        case '/': sb.Append('/'); break;
                        case 'n': sb.Append('\n'); break;
                        case 'r': sb.Append('\r'); break;
                        case 't': sb.Append('\t'); break;
                        case 'u':
                            if (i + 4 <= json.Length)
                            {
                                ushort u;
                                if (ushort.TryParse(json.Substring(i, 4), NumberStyles.HexNumber, CultureInfo.InvariantCulture, out u))
                                    sb.Append((char)u);
                                i += 4;
                            }
                            break;
                        default: sb.Append(esc); break;
                    }
                }
                else sb.Append(c);
            }
            return sb.ToString();
        }

        private static string JsonStr(string s)
        {
            if (s == null) return "\"\"";
            var sb = new StringBuilder(s.Length + 8);
            sb.Append('"');
            foreach (char c in s)
            {
                switch (c)
                {
                    case '"': sb.Append("\\\""); break;
                    case '\\': sb.Append("\\\\"); break;
                    case '\b': sb.Append("\\b"); break;
                    case '\f': sb.Append("\\f"); break;
                    case '\n': sb.Append("\\n"); break;
                    case '\r': sb.Append("\\r"); break;
                    case '\t': sb.Append("\\t"); break;
                    default:
                        if (c < ' ') sb.Append("\\u").Append(((int)c).ToString("x4", CultureInfo.InvariantCulture));
                        else sb.Append(c);
                        break;
                }
            }
            sb.Append('"');
            return sb.ToString();
        }

        private static List<string> TailscaleIps()
        {
            var outIps = new List<string>();
            foreach (string ip in AllInterfaceIps())
            {
                string[] octs = ip.Split('.');
                int o0, o1;
                if (octs.Length == 4 && int.TryParse(octs[0], out o0) && int.TryParse(octs[1], out o1))
                {
                    if (o0 == 100 && o1 >= 64 && o1 <= 127) outIps.Add(ip);
                }
            }
            return outIps;
        }

        private static List<string> LocalLanIps()
        {
            var outIps = new List<string>();
            try
            {
                using (var s = new Socket(AddressFamily.InterNetwork, SocketType.Dgram, ProtocolType.Udp))
                {
                    s.Connect("8.8.8.8", 80);
                    var ep = s.LocalEndPoint as IPEndPoint;
                    if (ep != null)
                    {
                        string ip = ep.Address.ToString();
                        if (!ip.StartsWith("127.", StringComparison.Ordinal)) outIps.Add(ip);
                    }
                }
            }
            catch { }
            foreach (string ip in AllInterfaceIps())
            {
                if (!outIps.Contains(ip) && !TailscaleIps().Contains(ip)) outIps.Add(ip);
            }
            return outIps;
        }

        private static List<string> AllInterfaceIps()
        {
            var ips = new List<string>();
            try
            {
                foreach (NetworkInterface ni in NetworkInterface.GetAllNetworkInterfaces())
                {
                    if (ni.OperationalStatus != OperationalStatus.Up) continue;
                    foreach (UnicastIPAddressInformation ua in ni.GetIPProperties().UnicastAddresses)
                    {
                        if (ua.Address.AddressFamily == AddressFamily.InterNetwork)
                        {
                            string ip = ua.Address.ToString();
                            if (!ip.StartsWith("127.", StringComparison.Ordinal) && !ip.StartsWith("169.254.", StringComparison.Ordinal) && !ips.Contains(ip))
                                ips.Add(ip);
                        }
                    }
                }
            }
            catch { }
            return ips;
        }

        private static void UdpDiscoveryLoop()
        {
            try
            {
                using (var udp = new UdpClient(DiscoveryPort))
                {
                    udp.Client.ReceiveTimeout = 1000;
                    while (!StopEvent.IsSet)
                    {
                        try
                        {
                            IPEndPoint remote = new IPEndPoint(IPAddress.Any, 0);
                            byte[] data = udp.Receive(ref remote);
                            string msg = Encoding.UTF8.GetString(data).Trim();
                            if (msg == "ANYVIDEO_DISCOVER")
                            {
                                var ips = LocalLanIps();
                                var sb = new StringBuilder("[");
                                for (int i = 0; i < ips.Count; i++)
                                {
                                    if (i > 0) sb.Append(',');
                                    sb.Append(JsonStr(ips[i]));
                                }
                                sb.Append(']');
                                string resp = "{"
                                    + "\"host\":" + JsonStr(Environment.MachineName)
                                    + ",\"port\":" + _port
                                    + ",\"ips\":" + sb
                                    + ",\"version\":" + JsonStr(Version)
                                    + ",\"pairRequired\":" + (_pairRequired ? "true" : "false")
                                    + "}";
                                byte[] rBytes = Encoding.UTF8.GetBytes(resp);
                                udp.Send(rBytes, rBytes.Length, remote);
                            }
                        }
                        catch (SocketException) { }
                        catch { }
                    }
                }
            }
            catch { }
        }

        private static string FindExe(string name)
        {
            string exeDir = AppDomain.CurrentDomain.BaseDirectory;
            string beside = Path.Combine(exeDir, name);
            if (File.Exists(beside)) return beside;
            string pathEnv = Environment.GetEnvironmentVariable("PATH") ?? "";
            foreach (string dir in pathEnv.Split(';'))
            {
                if (string.IsNullOrEmpty(dir)) continue;
                string c = Path.Combine(dir.Trim(), name);
                if (File.Exists(c)) return c;
            }
            return null;
        }

        private static string FindAdb()
        {
            string exeDir = AppDomain.CurrentDomain.BaseDirectory;
            string[] candidates = new string[]
            {
                Path.Combine(exeDir, "adb.exe"),
                @"C:\platform-tools\adb.exe",
                Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), @"Android\Sdk\platform-tools\adb.exe")
            };
            foreach (string c in candidates) if (File.Exists(c)) return c;
            return FindExe("adb.exe");
        }

        private static void TryStartAdbServer(string adb)
        {
            try
            {
                var psi = new ProcessStartInfo(adb, "start-server");
                psi.CreateNoWindow = true;
                psi.UseShellExecute = false;
                using (var p = Process.Start(psi)) if (p != null) p.WaitForExit(8000);
            }
            catch { }
        }

        private static string RunAdb(string adb, string args, int timeoutMs)
        {
            try
            {
                var psi = new ProcessStartInfo(adb, args);
                psi.CreateNoWindow = true;
                psi.UseShellExecute = false;
                psi.RedirectStandardOutput = true;
                psi.RedirectStandardError = true;
                using (var p = Process.Start(psi))
                {
                    if (p == null) return "";
                    string outStr = p.StandardOutput.ReadToEnd();
                    p.WaitForExit(timeoutMs);
                    return outStr ?? "";
                }
            }
            catch { return ""; }
        }

        private static List<string> ConnectedAdbSerials(string adb)
        {
            var res = new List<string>();
            string outStr = RunAdb(adb, "devices", 5000);
            string[] lines = outStr.Split(new[] { '\r', '\n' }, StringSplitOptions.RemoveEmptyEntries);
            for (int i = 1; i < lines.Length; i++)
            {
                string[] parts = lines[i].Split(new[] { ' ', '\t' }, StringSplitOptions.RemoveEmptyEntries);
                if (parts.Length >= 2 && parts[1] == "device") res.Add(parts[0]);
            }
            return res;
        }

        private static void AdbReverseLoop(string adb)
        {
            string lastJoined = null;
            string rule = "tcp:" + _port;
            while (!StopEvent.IsSet)
            {
                var active = new List<string>();
                try
                {
                    foreach (string serial in ConnectedAdbSerials(adb))
                    {
                        string lst = RunAdb(adb, "-s " + serial + " reverse --list", 5000);
                        if (lst.Contains(rule)) active.Add(serial);
                        else
                        {
                            RunAdb(adb, "-s " + serial + " reverse " + rule + " " + rule, 5000);
                            string check = RunAdb(adb, "-s " + serial + " reverse --list", 5000);
                            if (check.Contains(rule)) active.Add(serial);
                        }
                    }
                }
                catch { }
                active.Sort(StringComparer.Ordinal);
                string joined = string.Join(", ", active);
                if (joined != lastJoined)
                {
                    if (!_trayMode && active.Count > 0)
                        Console.WriteLine("[USB] Tunnel active (" + joined + "): 127.0.0.1:" + _port);
                    lastJoined = joined;
                }
                StopEvent.Wait(6000);
            }
        }

        private static void RemoveAdbReverse(string adb)
        {
            foreach (string serial in ConnectedAdbSerials(adb))
                RunAdb(adb, "-s " + serial + " reverse --remove tcp:" + _port, 3000);
        }

        private sealed class EntryMeta
        {
            public string Name;
            public string FullPath;
            public bool IsDir;
            public long Size;
            public long Mtime;
            public bool IsVideo;
            public bool IsAudio;
            public string Mime;
        }
    }
}
