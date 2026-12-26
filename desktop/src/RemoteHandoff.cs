using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Security.Cryptography;
using System.Text;
using System.Threading;
using System.Web.Script.Serialization;

namespace DshRelay
{
    /// <summary>局域网账号交接：把本机 ds-harness-remote 已登录账号交付给已确认的手表。</summary>
    public class RemoteHandoffHost : IDisposable
    {
        public const string ServiceTag = "dsh-watch-remote-handoff/1";
        private const int DefaultPort = 19390;
        private const int DiscoveryPort = 19391;
        private const int PendingTtlMs = 120000;
        private static readonly JavaScriptSerializer Json = new JavaScriptSerializer();
        private readonly int port;
        private readonly string statePath;
        private readonly Action<string> log;
        private TcpListener listener;
        private UdpClient beacon;
        private UdpClient sender;
        private volatile bool stopping;
        private readonly object gate = new object();
        private readonly Dictionary<string, BindRequest> pending = new Dictionary<string, BindRequest>();
        private readonly Dictionary<string, TrustedWatch> trusted = new Dictionary<string, TrustedWatch>();
        private Timer beaconTimer;

        public event Action<BindRequest> PendingRequested;

        public class TrustedWatch
        {
            public string WatchId = "";
            public string Name = "";
            public string ClientDeviceId = "";
            public string SecretHash = "";
            public long TrustedAt;
        }

        public class BindRequest
        {
            public string Id = "";
            public string WatchId = "";
            public string Name = "";
            public string Model = "";
            public string ClientPublicKey = "";
            public string ClientVersion = "1.0.0";
            public string Address = "";
            public long CreatedAt;
            public string Status = "pending";
            public string Error = "";
            public Dictionary<string, object> Result;
        }

        public RemoteHandoffHost(string stateDirectory, Action<string> log)
        {
            this.log = log ?? delegate { };
            Json.MaxJsonLength = 64 * 1024 * 1024;
            // .NET Framework 4.x 默认不一定启用 TLS 1.2，账号服务器只接受现代 TLS。
            ServicePointManager.SecurityProtocol = SecurityProtocolType.Tls12;
            ServicePointManager.Expect100Continue = false;
            port = DefaultPort;
            try
            {
                string overridePort = Environment.GetEnvironmentVariable("DSH_RELAY_PORT");
                int parsed;
                if (!string.IsNullOrEmpty(overridePort) && int.TryParse(overridePort, out parsed)
                    && parsed > 0 && parsed <= 65535) port = parsed;
            }
            catch { }
            statePath = PickStatePath(stateDirectory);
            LoadState();
        }

        private static string PickStatePath(string preferredDirectory)
        {
            var candidates = new List<string>();
            try { candidates.Add(Path.Combine(preferredDirectory, "data")); } catch { }
            try
            {
                candidates.Add(Path.Combine(
                    Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "dsh-relay"));
            }
            catch { }
            foreach (string directory in candidates)
            {
                try
                {
                    Directory.CreateDirectory(directory);
                    string probe = Path.Combine(directory, ".handoff-write-test");
                    File.WriteAllText(probe, "ok");
                    File.Delete(probe);
                    return Path.Combine(directory, "remote-handoff.json");
                }
                catch { }
            }
            return Path.Combine(preferredDirectory, "remote-handoff.json");
        }

        public int Port { get { return port; } }

        public void Start()
        {
            stopping = false;
            listener = new TcpListener(IPAddress.Any, port);
            listener.Start();
            var thread = new Thread(AcceptLoop);
            thread.IsBackground = true;
            thread.Name = "remote-handoff-http";
            thread.Start();
            StartBeacon();
            log("remote 账号交接助手已启动，局域网端口 " + port.ToString());
        }

        public void Stop()
        {
            stopping = true;
            try { if (listener != null) listener.Stop(); } catch { }
            try { if (beaconTimer != null) beaconTimer.Dispose(); } catch { }
            try { if (beacon != null) beacon.Close(); } catch { }
            try { if (sender != null) sender.Close(); } catch { }
            log("remote 账号交接助手已停止");
        }

        public void Dispose() { Stop(); }

        private void LoadState()
        {
            try
            {
                if (!File.Exists(statePath)) return;
                string text = File.ReadAllText(statePath, Encoding.UTF8);
                var root = Json.DeserializeObject(text) as Dictionary<string, object>;
                if (root == null) return;
                object raw;
                if (root.TryGetValue("trustedWatches", out raw))
                {
                    var list = raw as System.Collections.ArrayList;
                    if (list != null)
                    {
                        foreach (object item in list)
                        {
                            var map = item as Dictionary<string, object>;
                            if (map == null) continue;
                            var watch = new TrustedWatch();
                            watch.WatchId = Text(map, "watchId");
                            watch.Name = Text(map, "name");
                            watch.ClientDeviceId = Text(map, "clientDeviceId");
                            watch.SecretHash = Text(map, "secretHash");
                            watch.TrustedAt = Long(map, "trustedAt");
                            if (watch.WatchId.Length > 0 && watch.SecretHash.Length > 0) trusted[watch.WatchId] = watch;
                        }
                    }
                }
            }
            catch (Exception error) { log("读取交接存档失败：" + error.Message); }
        }

        private void SaveState()
        {
            try
            {
                var list = new List<object>();
                foreach (TrustedWatch watch in trusted.Values)
                {
                    var map = new Dictionary<string, object>();
                    map["watchId"] = watch.WatchId;
                    map["name"] = watch.Name;
                    map["clientDeviceId"] = watch.ClientDeviceId;
                    map["secretHash"] = watch.SecretHash;
                    map["trustedAt"] = watch.TrustedAt;
                    list.Add(map);
                }
                var root = new Dictionary<string, object>();
                root["schemaVersion"] = 1;
                root["trustedWatches"] = list;
                File.WriteAllText(statePath, Json.Serialize(root), new UTF8Encoding(false));
            }
            catch (Exception error) { log("保存交接存档失败：" + error.Message); }
        }

        // ------------------------------------------------------------ HTTP

        private void AcceptLoop()
        {
            while (!stopping)
            {
                try
                {
                    TcpClient client = listener.AcceptTcpClient();
                    string address = "";
                    try { address = ((IPEndPoint)client.Client.RemoteEndPoint).Address.ToString(); } catch { }
                    ThreadPool.QueueUserWorkItem(delegate (object state)
                    {
                        TcpClient captured = (TcpClient)state;
                        try
                        {
                            using (captured)
                            using (NetworkStream stream = captured.GetStream())
                            {
                                stream.ReadTimeout = 10000;
                                stream.WriteTimeout = 10000;
                                Http.Request request = Http.ReadRequest(stream);
                                if (request == null) return;
                                request.ClientAddress = address;
                                Http.Response response = Route(request);
                                Http.WriteResponse(stream, response);
                            }
                        }
                        catch { try { captured.Close(); } catch { } }
                    }, client);
                }
                catch
                {
                    if (stopping) return;
                }
            }
        }

        private Http.Response Route(Http.Request request)
        {
            string path = request.Path;
            string client = request.ClientAddress ?? "";
            try
            {
                if (path == "/" || path == "/index.html")
                {
                    if (!IsLoopback(client)) return Error(403, "控制面板只在本机可访问");
                    return Http.Text(200, "text/html; charset=utf-8", BuildPanelHtml());
                }
                if (path == "/local/state" && request.Method == "GET")
                {
                    if (!IsLoopback(client)) return Error(403, "只允许本机访问");
                    return Http.Json(200, BuildLocalState());
                }
                if (path == "/local/approve" && request.Method == "POST")
                {
                    if (!IsLoopback(client)) return Error(403, "只允许本机访问");
                    var body = ParseBody(request);
                    string id = Text(body, "id");
                    bool ok = ApproveNow(id);
                    return Http.Json(ok ? 200 : 409, Simple(ok ? "已同意" : "请求已失效"));
                }
                if (path == "/local/deny" && request.Method == "POST")
                {
                    if (!IsLoopback(client)) return Error(403, "只允许本机访问");
                    var body = ParseBody(request);
                    Deny(Text(body, "id"));
                    return Http.Json(200, Simple("已拒绝"));
                }
                if (path == "/handoff/status" && request.Method == "GET")
                {
                    return Http.Json(200, BuildPublicStatus());
                }
                if (path == "/handoff/request" && request.Method == "POST")
                {
                    return RequestBind(request);
                }
                if (path == "/handoff/result" && request.Method == "GET")
                {
                    return BindResult(request);
                }
                if (path == "/handoff/resume" && request.Method == "POST")
                {
                    return Resume(request);
                }
                return Error(404, "未知接口");
            }
            catch (Exception error)
            {
                log("处理 " + path + " 失败：" + error.Message);
                return Error(500, error.Message);
            }
        }

        public Dictionary<string, object> BuildLocalState()
        {
            var map = new Dictionary<string, object>();
            map["ok"] = true;
            map["service"] = ServiceTag;
            map["port"] = port;
            map["name"] = Environment.MachineName;
            map["autostart"] = Autostart.IsEnabled();
            var accounts = new List<object>();
            foreach (RemotePluginAccount account in RemotePluginAccount.FindAll()) accounts.Add(account.ToPublicMap());
            map["accounts"] = accounts;
            var watches = new List<object>();
            lock (gate)
            {
                foreach (TrustedWatch watch in trusted.Values)
                {
                    var item = new Dictionary<string, object>();
                    item["watchId"] = watch.WatchId;
                    item["name"] = watch.Name;
                    item["clientDeviceId"] = watch.ClientDeviceId;
                    item["trustedAt"] = watch.TrustedAt;
                    watches.Add(item);
                }
                var requests = new List<object>();
                PrunePendingLocked();
                foreach (BindRequest entry in pending.Values)
                {
                    var item = new Dictionary<string, object>();
                    item["id"] = entry.Id;
                    item["watchId"] = entry.WatchId;
                    item["name"] = entry.Name;
                    item["model"] = entry.Model;
                    item["address"] = entry.Address;
                    item["status"] = entry.Status;
                    item["error"] = entry.Error;
                    item["createdAt"] = entry.CreatedAt;
                    requests.Add(item);
                }
                map["requests"] = requests;
            }
            map["trusted"] = watches;
            return map;
        }

        private Dictionary<string, object> BuildPublicStatus()
        {
            var map = new Dictionary<string, object>();
            map["ok"] = true;
            map["service"] = ServiceTag;
            map["name"] = Environment.MachineName;
            map["port"] = port;
            var accounts = new List<object>();
            foreach (RemotePluginAccount account in RemotePluginAccount.FindAll()) accounts.Add(account.ToDiscoveryMap());
            map["accounts"] = accounts;
            return map;
        }

        private List<object> DiscoveryAccounts()
        {
            var accounts = new List<object>();
            foreach (RemotePluginAccount account in RemotePluginAccount.FindAll()) accounts.Add(account.ToDiscoveryMap());
            return accounts;
        }

        private Http.Response RequestBind(Http.Request request)
        {
            var body = ParseBody(request);
            string watchId = Text(body, "watchId");
            string publicKey = Text(body, "clientPublicKey");
            if (watchId.Length == 0 || publicKey.Length == 0) return Error(400, "缺少手表标识或公钥");
            try { byte[] key = Base64UrlDecode(publicKey); if (key.Length != 32) return Error(400, "公钥格式不对"); }
            catch { return Error(400, "公钥格式不对"); }

            lock (gate)
            {
                PrunePendingLocked();
                int pendingCount = 0;
                foreach (BindRequest existing in pending.Values)
                {
                    if (existing.Status == "pending") pendingCount++;
                    if (existing.Address == request.ClientAddress
                        && NowMs() - existing.CreatedAt < 15000) return Error(429, "请求太频繁，请稍等");
                }
                if (pendingCount >= 3) return Error(429, "待确认请求太多，请先在电脑上处理");
                var entry = new BindRequest();
                entry.Id = RandomToken(18);
                entry.WatchId = watchId;
                entry.Name = Text(body, "name");
                if (entry.Name.Length == 0) entry.Name = "DSH 手表";
                entry.Model = Text(body, "model");
                entry.ClientPublicKey = publicKey;
                entry.ClientVersion = Text(body, "clientVersion");
                if (entry.ClientVersion.Length == 0) entry.ClientVersion = "1.0.0";
                entry.Address = request.ClientAddress ?? "";
                entry.CreatedAt = NowMs();
                entry.Status = "pending";
                pending[entry.Id] = entry;
                log("收到手表绑定请求：" + entry.Name + "（" + entry.Address + "）");
            }
            BindRequest notify = null;
            lock (gate)
            {
                foreach (BindRequest entry in pending.Values)
                {
                    if (entry.WatchId == watchId && entry.Status == "pending") { notify = entry; break; }
                }
            }
            Action<BindRequest> handler = PendingRequested;
            if (handler != null && notify != null) { try { handler(notify); } catch { } }
            var result = new Dictionary<string, object>();
            result["ok"] = true;
            result["requestId"] = notify == null ? "" : notify.Id;
            result["state"] = "pending";
            return Http.Json(200, result);
        }

        private Http.Response BindResult(Http.Request request)
        {
            string id = Query(request, "id");
            BindRequest entry = null;
            lock (gate)
            {
                PrunePendingLocked();
                pending.TryGetValue(id, out entry);
            }
            if (entry == null) return Error(404, "绑定请求不存在或已过期");
            var map = new Dictionary<string, object>();
            lock (gate) { entry = pending[id]; }
            if (entry == null) return Error(404, "绑定请求不存在或已过期");
            if (entry.Status == "pending" || entry.Status == "approving")
            {
                map["ok"] = true;
                map["state"] = "pending";
                return Http.Json(200, map);
            }
            if (entry.Status == "denied")
            {
                map["ok"] = false;
                map["state"] = "denied";
                map["error"] = entry.Error.Length > 0 ? entry.Error : "电脑上拒绝了这次绑定";
                return Http.Json(200, map);
            }
            if (entry.Result == null) return Error(409, "绑定结果尚未就绪");
            map = new Dictionary<string, object>(entry.Result);
            map["ok"] = true;
            map["state"] = "approved";
            entry.Result = null; // 一次性交付；之后由手表凭 bindingSecret 走 resume。
            entry.Status = "consumed";
            return Http.Json(200, map);
        }

        private Http.Response Resume(Http.Request request)
        {
            var body = ParseBody(request);
            string watchId = Text(body, "watchId");
            string secret = Text(body, "bindingSecret");
            TrustedWatch watch;
            lock (gate) { trusted.TryGetValue(watchId, out watch); }
            if (watch == null || !FixedEquals(watch.SecretHash, HashSecret(secret))) return Error(403, "手表尚未在电脑上确认");
            RemotePluginAccount account = PickAccount(Text(body, "hostDeviceId"));
            if (account == null) return Error(503, "电脑上的 remote 插件未在线，请打开 DSH 并确认 Remote 已登录");
            bool reissue = Bool(body, "reissue");
            if (!reissue)
            {
                var info = new Dictionary<string, object>();
                info["ok"] = true;
                info["state"] = "approved";
                info["serverUrl"] = account.ServerUrl;
                info["account"] = account.Account;
                info["host"] = account.ToHostMap();
                info["watchId"] = watchId;
                return Http.Json(200, info);
            }
            string publicKey = Text(body, "clientPublicKey");
            try { if (Base64UrlDecode(publicKey).Length != 32) return Error(400, "公钥格式不对"); }
            catch { return Error(400, "公钥格式不对"); }
            try
            {
                string clientVersion = Text(body, "clientVersion");
                var bundle = RegisterWatchClient(account, publicKey, watch.Name,
                    clientVersion.Length == 0 ? "1.0.0" : clientVersion);
                bundle["ok"] = true;
                bundle["state"] = "approved";
                bundle["watchId"] = watchId;
                bundle["bindingSecret"] = secret;
                return Http.Json(200, bundle);
            }
            catch (Exception error)
            {
                log("重新登记手表失败：" + error.Message);
                return Error(502, error.Message);
            }
        }

        private static RemotePluginAccount PickAccount(string hostDeviceId)
        {
            List<RemotePluginAccount> all = RemotePluginAccount.FindAll();
            if (hostDeviceId != null && hostDeviceId.Length > 0)
            {
                foreach (RemotePluginAccount account in all)
                    if (account.HostDeviceId == hostDeviceId) return account;
                return null;
            }
            foreach (RemotePluginAccount account in all) if (account.FreshAccessToken.Length > 0) return account;
            return all.Count > 0 ? all[0] : null;
        }

        public void Deny(string requestId)
        {
            lock (gate)
            {
                BindRequest entry;
                if (pending.TryGetValue(requestId, out entry) && entry.Status == "pending")
                {
                    entry.Status = "denied";
                    entry.Error = "电脑上拒绝了这次绑定";
                }
            }
        }

        /// <summary>电脑端确认后同步向账号服务器登记手表客户端并生成一次性结果。</summary>
        public bool ApproveNow(string requestId)
        {
            BindRequest entry;
            lock (gate)
            {
                if (!pending.TryGetValue(requestId, out entry) || entry.Status != "pending") return false;
                entry.Status = "approving";
            }
            try
            {
                RemotePluginAccount account = PickAccount("");
                if (account == null) throw new InvalidOperationException("电脑上的 remote 插件未在线，请先打开 DSH 并登录 Remote 插件");
                string secret = RandomToken(32);
                Dictionary<string, object> bundle = RegisterWatchClient(account, entry.ClientPublicKey,
                    entry.Name, entry.ClientVersion);
                bundle["bindingSecret"] = secret;
                bundle["watchId"] = entry.WatchId;
                var watch = new TrustedWatch();
                watch.WatchId = entry.WatchId;
                watch.Name = entry.Name;
                watch.ClientDeviceId = Convert.ToString(bundle["clientDeviceId"]);
                watch.SecretHash = HashSecret(secret);
                watch.TrustedAt = NowMs();
                lock (gate)
                {
                    trusted[watch.WatchId] = watch;
                    SaveState();
                    entry.Result = bundle;
                    entry.Status = "approved";
                }
                log("已同意手表绑定：" + entry.Name);
                return true;
            }
            catch (Exception error)
            {
                lock (gate)
                {
                    entry.Status = "denied";
                    entry.Error = error.Message;
                }
                log("登记手表失败：" + error.Message);
                return false;
            }
        }

        private Dictionary<string, object> RegisterWatchClient(RemotePluginAccount account, string clientPublicKey,
            string watchName, string clientVersion)
        {
            string token = EnsureFreshAccessToken(account);
            if (token.Length == 0) throw new InvalidOperationException("remote 插件令牌尚未就绪，请稍候");
            string clientDeviceId = Guid.NewGuid().ToString();
            var device = new Dictionary<string, object>();
            device["deviceId"] = clientDeviceId;
            device["name"] = watchName.Length > 0 ? watchName : "DSH 手表";
            device["role"] = "client";
            device["platform"] = "android";
            device["identityKey"] = clientPublicKey;
            device["clientVersion"] = clientVersion.Length > 0 ? clientVersion : "1.0.0";
            var body = new Dictionary<string, object>();
            body["v"] = 1;
            body["device"] = device;
            Dictionary<string, object> tokens = UpstreamJson("POST", account.ServerUrl + "/api/v1/devices/register-owned-role", body, token);
            string access = Text(tokens, "accessToken");
            string refresh = Text(tokens, "refreshToken");
            if (access.Length == 0 || refresh.Length == 0) throw new InvalidOperationException("账号服务器没有返回完整令牌");
            var bundle = new Dictionary<string, object>();
            bundle["serverUrl"] = account.ServerUrl;
            bundle["account"] = account.Account;
            bundle["clientDeviceId"] = clientDeviceId;
            bundle["accessToken"] = access;
            bundle["refreshToken"] = refresh;
            bundle["accessTokenExpiresAt"] = Long(tokens, "accessTokenExpiresAt");
            bundle["refreshTokenExpiresAt"] = Long(tokens, "refreshTokenExpiresAt");
            bundle["host"] = account.ToHostMap();
            return bundle;
        }

        /// <summary>
        /// 插件访问令牌通常 10 分钟过期，插件只在需要访问服务器时才刷新。
        /// 交接助手需要登记手表客户端，所以使用与插件相同的队列锁续期并写回，
        /// 避免插件和助手同时轮换 refresh token 导致登录链断裂。
        /// </summary>
        private static string EnsureFreshAccessToken(RemotePluginAccount account)
        {
            long now = (long)(DateTime.UtcNow - new DateTime(1970, 1, 1, 0, 0, 0, DateTimeKind.Utc)).TotalMilliseconds;
            if (account.FreshAccessToken.Length > 0) return account.FreshAccessToken;
            string credentialPath = account.SourcePath;
            string directory = Path.GetDirectoryName(credentialPath);
            string holder = AcquireQueueLock(Path.Combine(directory, "server-credentials.json.refresh-lock"));
            try
            {
                var latest = RemotePluginAccount.ReadJson(credentialPath);
                if (latest == null) throw new InvalidOperationException("找不到 remote 插件凭据");
                if (Long(latest, "accessTokenExpiresAt") > now + 30000)
                {
                    account.FreshAccessToken = Text(latest, "accessToken");
                    return account.FreshAccessToken;
                }
                string refresh = Text(latest, "refreshToken");
                if (refresh.Length == 0) throw new InvalidOperationException("remote 插件登录已过期，请重新登录 Remote 插件");
                var body = new Dictionary<string, object>();
                body["deviceId"] = Text(latest, "deviceId");
                body["refreshToken"] = refresh;
                string serverUrl = Text(latest, "serverUrl").TrimEnd('/');
                Dictionary<string, object> tokens = UpstreamJson("POST", serverUrl + "/api/v1/auth/refresh", body, null);
                string access = Text(tokens, "accessToken");
                string rotated = Text(tokens, "refreshToken");
                if (access.Length == 0 || rotated.Length == 0) throw new InvalidOperationException("账号服务器没有返回新的 remote 插件令牌");
                latest["accessToken"] = access;
                latest["accessTokenExpiresAt"] = Long(tokens, "accessTokenExpiresAt");
                latest["refreshToken"] = rotated;
                latest["refreshTokenExpiresAt"] = Long(tokens, "refreshTokenExpiresAt");
                WriteJsonAtomic(credentialPath, latest);
                AdvanceAuthorizationGeneration(credentialPath);
                account.FreshAccessToken = access;
                return access;
            }
            finally
            {
                ReleaseQueueLock(holder);
            }
        }

        private static string AcquireQueueLock(string markerPath)
        {
            string directory = Path.GetDirectoryName(markerPath);
            Directory.CreateDirectory(directory);
            string marker = null;
            try { if (File.Exists(markerPath)) marker = File.ReadAllText(markerPath); } catch { }
            if (marker == null)
            {
                try { File.WriteAllText(markerPath, "DSH_REFRESH_LOCK_V2\n", new UTF8Encoding(false)); }
                catch (IOException) { }
            }
            string id = Process.GetCurrentProcess().Id + "-" + Guid.NewGuid().ToString("D");
            string prefix = Path.GetFileName(markerPath) + ".holder-";
            string holderPath = markerPath + ".holder-" + id;
            File.WriteAllText(holderPath, id + " choosing\n", new UTF8Encoding(false));
            try
            {
                int maxTicket = 0;
                foreach (string file in Directory.GetFiles(directory, prefix + "*"))
                {
                    if (file.EndsWith(".tmp", StringComparison.OrdinalIgnoreCase)) continue;
                    string content;
                    try { content = File.ReadAllText(file); } catch { continue; }
                    string[] parts = content.Trim().Split(' ');
                    int ticket;
                    if (parts.Length == 2 && int.TryParse(parts[1], out ticket) && ticket > maxTicket) maxTicket = ticket;
                }
                int myTicket = maxTicket + 1;
                File.WriteAllText(holderPath, id + " " + myTicket.ToString() + "\n", new UTF8Encoding(false));
                long deadline = (long)(DateTime.UtcNow - new DateTime(1970, 1, 1, 0, 0, 0, DateTimeKind.Utc)).TotalMilliseconds + 15000;
                while (true)
                {
                    bool waiting = false;
                    foreach (string file in Directory.GetFiles(directory, prefix + "*"))
                    {
                        if (file.EndsWith(".tmp", StringComparison.OrdinalIgnoreCase)) continue;
                        string otherId = Path.GetFileName(file).Substring(prefix.Length);
                        if (otherId == id) continue;
                        if (!IsProcessAlive(otherId)) { try { File.Delete(file); } catch { } continue; }
                        string content;
                        try { content = File.ReadAllText(file).Trim(); } catch { continue; }
                        string[] parts = content.Split(' ');
                        int otherTicket;
                        bool choosing = parts.Length == 2 && parts[1] == "choosing";
                        bool valid = parts.Length == 2 && (choosing || int.TryParse(parts[1], out otherTicket));
                        if (!valid) continue;
                        int parsed = 0;
                        if (!choosing) int.TryParse(parts[1], out parsed);
                        if (choosing || parsed < myTicket || (parsed == myTicket && string.CompareOrdinal(otherId, id) < 0))
                        {
                            waiting = true;
                            break;
                        }
                    }
                    if (!waiting) return holderPath;
                    if ((long)(DateTime.UtcNow - new DateTime(1970, 1, 1, 0, 0, 0, DateTimeKind.Utc)).TotalMilliseconds > deadline)
                        throw new InvalidOperationException("等待 remote 插件凭据刷新锁超时");
                    Thread.Sleep(50);
                }
            }
            catch
            {
                ReleaseQueueLock(holderPath);
                throw;
            }
        }

        private static void ReleaseQueueLock(string holderPath)
        {
            try { if (!string.IsNullOrEmpty(holderPath) && File.Exists(holderPath)) File.Delete(holderPath); } catch { }
        }

        private static bool IsProcessAlive(string holderId)
        {
            try
            {
                int dash = holderId.IndexOf('-');
                if (dash <= 0) return false;
                int pid;
                if (!int.TryParse(holderId.Substring(0, dash), out pid)) return false;
                using (Process process = Process.GetProcessById(pid)) return !process.HasExited;
            }
            catch { return false; }
        }

        private static void WriteJsonAtomic(string path, Dictionary<string, object> map)
        {
            string json = Json.Serialize(map);
            string temp = path + ".handoff.tmp";
            File.WriteAllText(temp, json, new UTF8Encoding(false));
            try
            {
                File.Replace(temp, path, null);
            }
            catch
            {
                File.Copy(temp, path, true);
                try { File.Delete(temp); } catch { }
            }
        }

        private static void AdvanceAuthorizationGeneration(string credentialPath)
        {
            try
            {
                string full = Path.GetFullPath(credentialPath);
                string[] parts = full.Split(new char[] { Path.DirectorySeparatorChar, Path.AltDirectorySeparatorChar });
                int rootIndex = -1;
                for (int i = parts.Length - 1; i >= 0; i--)
                {
                    if ((parts[i] == "remote" || parts[i] == "ds-harness-remote")
                        && (i == parts.Length - 1 || (i + 4 < parts.Length && parts[i + 1] == "servers")))
                    {
                        rootIndex = i;
                        break;
                    }
                }
                if (rootIndex < 1 || rootIndex + 4 >= parts.Length) return;
                var prefix = new List<string>();
                for (int i = 0; i < rootIndex; i++) prefix.Add(parts[i]);
                string root = string.Join(Path.DirectorySeparatorChar.ToString(), prefix.ToArray());
                if (root.Length == 0) root = Path.GetPathRoot(full);
                string hash = parts[rootIndex + 2];
                string role = parts[rootIndex + 3];
                string generation = Path.Combine(root, ".ds-harness-remote-migration", "authorization",
                    "servers", hash, role, "generation.json");
                Directory.CreateDirectory(Path.GetDirectoryName(generation));
                File.WriteAllText(generation, Json.Serialize(Guid.NewGuid().ToString("D")), new UTF8Encoding(false));
            }
            catch { }
        }

        private static Dictionary<string, object> UpstreamJson(string method, string url, Dictionary<string, object> body, string bearer)
        {
            HttpWebRequest request = (HttpWebRequest)WebRequest.Create(url);
            request.Method = method;
            request.Timeout = 30000;
            request.ReadWriteTimeout = 30000;
            request.Accept = "application/json";
            request.ContentType = "application/json; charset=utf-8";
            request.Headers["authorization"] = "Bearer " + bearer;
            if (body != null)
            {
                byte[] payload = new UTF8Encoding(false).GetBytes(Json.Serialize(body));
                request.ContentLength = payload.Length;
                using (Stream output = request.GetRequestStream()) output.Write(payload, 0, payload.Length);
            }
            try
            {
                using (WebResponse response = request.GetResponse())
                using (Stream stream = response.GetResponseStream())
                using (var reader = new StreamReader(stream, Encoding.UTF8))
                {
                    string text = reader.ReadToEnd();
                    return Json.DeserializeObject(text) as Dictionary<string, object> ?? new Dictionary<string, object>();
                }
            }
            catch (WebException error)
            {
                string detail = error.Message;
                try
                {
                    if (error.Response != null)
                    {
                        using (var reader = new StreamReader(error.Response.GetResponseStream(), Encoding.UTF8))
                        {
                            string text = reader.ReadToEnd();
                            var parsed = Json.DeserializeObject(text) as Dictionary<string, object>;
                            if (parsed != null)
                            {
                                var err = parsed.ContainsKey("error") ? parsed["error"] as Dictionary<string, object> : null;
                                if (err != null)
                                {
                                    string code = Text(err, "code");
                                    string msg = Text(err, "message");
                                    throw new InvalidOperationException((code.Length > 0 ? code + ": " : "") + msg);
                                }
                            }
                            if (text.Length > 0) detail = text;
                        }
                    }
                }
                catch (InvalidOperationException) { throw; }
                catch { }
                throw new InvalidOperationException("连接账号服务器失败：" + detail);
            }
        }

        // ------------------------------------------------------------ UDP 发现

        private void StartBeacon()
        {
            try
            {
                beacon = new UdpClient();
                beacon.Client.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.ReuseAddress, true);
                beacon.Client.Bind(new IPEndPoint(IPAddress.Any, DiscoveryPort));
                sender = new UdpClient();
                sender.EnableBroadcast = true;
                beaconTimer = new Timer(delegate
                {
                    try
                    {
                        if (stopping) return;
                        var payload = BuildBeacon();
                        sender.Send(payload, payload.Length, new IPEndPoint(IPAddress.Broadcast, DiscoveryPort));
                        foreach (string target in SubnetBroadcasts())
                        {
                            try { sender.Send(payload, payload.Length, new IPEndPoint(IPAddress.Parse(target), DiscoveryPort)); }
                            catch { }
                        }
                    }
                    catch { }
                }, null, 0, 2000);
                var thread = new Thread(ListenQueries);
                thread.IsBackground = true;
                thread.Name = "remote-handoff-discovery";
                thread.Start();
            }
            catch (Exception error) { log("UDP 发现启动失败：" + error.Message); }
        }

        private byte[] BuildBeacon()
        {
            var map = new Dictionary<string, object>();
            map["service"] = ServiceTag;
            map["port"] = port;
            map["name"] = Environment.MachineName;
            map["accounts"] = DiscoveryAccounts();
            return Encoding.UTF8.GetBytes(Json.Serialize(map));
        }

        private void ListenQueries()
        {
            while (!stopping)
            {
                try
                {
                    IPEndPoint remote = new IPEndPoint(IPAddress.Any, 0);
                    byte[] data = beacon.Receive(ref remote);
                    string text = Encoding.UTF8.GetString(data);
                    if (text.IndexOf("dsh-watch-query", StringComparison.Ordinal) < 0) continue;
                    if (text.IndexOf("remote", StringComparison.OrdinalIgnoreCase) < 0) continue;
                    byte[] reply = BuildBeacon();
                    sender.Send(reply, reply.Length, remote);
                }
                catch { if (stopping) return; }
            }
        }

        private static List<string> SubnetBroadcasts()
        {
            var list = new List<string>();
            try
            {
                foreach (NetworkInterface nic in NetworkInterface.GetAllNetworkInterfaces())
                {
                    if (nic.OperationalStatus != OperationalStatus.Up) continue;
                    if (nic.NetworkInterfaceType == NetworkInterfaceType.Loopback) continue;
                    foreach (UnicastIPAddressInformation info in nic.GetIPProperties().UnicastAddresses)
                    {
                        if (info.Address.AddressFamily != AddressFamily.InterNetwork) continue;
                        byte[] bytes = info.Address.GetAddressBytes();
                        int prefix = info.PrefixLength;
                        if (prefix <= 0 || prefix >= 32) continue;
                        uint ip = ((uint)bytes[0] << 24) | ((uint)bytes[1] << 16) | ((uint)bytes[2] << 8) | bytes[3];
                        uint mask = 0xffffffffu << (32 - prefix);
                        uint broadcast = ip | ~mask;
                        list.Add(new IPAddress(new byte[] {
                            (byte)(broadcast >> 24), (byte)(broadcast >> 16),
                            (byte)(broadcast >> 8), (byte)broadcast }).ToString());
                    }
                }
            }
            catch { }
            return list;
        }

        // ------------------------------------------------------------ 小工具

        private void PrunePendingLocked()
        {
            long now = NowMs();
            var expired = new List<string>();
            foreach (var pair in pending)
            {
                if (now - pair.Value.CreatedAt > PendingTtlMs || pair.Value.Status == "consumed")
                {
                    if (pair.Value.Status != "approved" && pair.Value.Status != "approving") expired.Add(pair.Key);
                }
            }
            foreach (string key in expired) pending.Remove(key);
        }

        private static long NowMs()
        {
            return (long)(DateTime.UtcNow - new DateTime(1970, 1, 1, 0, 0, 0, DateTimeKind.Utc)).TotalMilliseconds;
        }

        private static Dictionary<string, object> ParseBody(Http.Request request)
        {
            try
            {
                return Json.DeserializeObject(request.BodyText ?? "") as Dictionary<string, object>
                    ?? new Dictionary<string, object>();
            }
            catch { return new Dictionary<string, object>(); }
        }

        private static bool IsLoopback(string address)
        {
            IPAddress ip;
            if (!IPAddress.TryParse(address ?? "", out ip)) return false;
            return IPAddress.IsLoopback(ip);
        }

        private static string Query(Http.Request request, string key)
        {
            string value;
            return request.Query.TryGetValue(key, out value) ? (value ?? "") : "";
        }

        internal static string Text(Dictionary<string, object> map, string key)
        {
            if (map == null) return "";
            object value;
            if (!map.TryGetValue(key, out value) || value == null) return "";
            return Convert.ToString(value);
        }

        internal static long Long(Dictionary<string, object> map, string key)
        {
            if (map == null) return 0L;
            object value;
            if (!map.TryGetValue(key, out value) || value == null) return 0L;
            try { return Convert.ToInt64(value); } catch { return 0L; }
        }

        private static bool Bool(Dictionary<string, object> map, string key)
        {
            if (map == null) return false;
            object value;
            if (!map.TryGetValue(key, out value) || value == null) return false;
            if (value is bool) return (bool)value;
            return string.Equals(Convert.ToString(value), "true", StringComparison.OrdinalIgnoreCase);
        }

        private static Http.Response Error(int status, string message)
        {
            var map = new Dictionary<string, object>();
            map["ok"] = false;
            map["error"] = message;
            return Http.Json(status, map);
        }

        private static Dictionary<string, object> Simple(string message)
        {
            var map = new Dictionary<string, object>();
            map["ok"] = true;
            map["message"] = message;
            return map;
        }

        private static string RandomToken(int byteCount)
        {
            byte[] bytes = new byte[byteCount];
            using (var rng = new RNGCryptoServiceProvider()) rng.GetBytes(bytes);
            return Base64UrlEncode(bytes);
        }

        private static string HashSecret(string secret)
        {
            using (SHA256 sha = SHA256.Create())
            {
                byte[] hash = sha.ComputeHash(Encoding.UTF8.GetBytes(secret ?? ""));
                return BitConverter.ToString(hash).Replace("-", "").ToLowerInvariant();
            }
        }

        private static bool FixedEquals(string a, string b)
        {
            if (a == null || b == null || a.Length != b.Length) return false;
            int diff = 0;
            for (int i = 0; i < a.Length; i++) diff |= a[i] ^ b[i];
            return diff == 0;
        }

        internal static string Base64UrlEncode(byte[] bytes)
        {
            return Convert.ToBase64String(bytes).TrimEnd('=').Replace('+', '-').Replace('/', '_');
        }

        internal static byte[] Base64UrlDecode(string text)
        {
            string value = (text ?? "").Replace('-', '+').Replace('_', '/');
            while (value.Length % 4 != 0) value += "=";
            return Convert.FromBase64String(value);
        }

        private string BuildPanelHtml()
        {
            return "<!doctype html><meta charset=utf-8><title>DSH Remote 交接助手</title>"
                + "<style>body{font-family:Segoe UI,Microsoft YaHei,sans-serif;background:#111;color:#eee;padding:28px}"
                + "code{background:#222;padding:2px 6px;border-radius:4px}li{margin:8px 0}</style>"
                + "<h2>DSH Remote 账号交接助手</h2>"
                + "<p>旧中继已停用。本程序只在局域网内把本机 ds-harness-remote 插件账号交给已确认的手表。</p>"
                + "<p>状态与已确认手表请查看托盘窗口；接口：<code>/handoff/status</code>、<code>/handoff/request</code>。</p>";
        }

    }

    /// <summary>本机已登录的 ds-harness-remote 插件主机。</summary>
    public class RemotePluginAccount
    {
        public string Account = "";
        public string ServerUrl = "";
        public string HostDeviceId = "";
        public string HostName = "";
        public string HostPublicKey = "";
        public string HostPlatform = "";
        public string HostClientVersion = "";
        public string FreshAccessToken = "";
        public string SourcePath = "";

        public Dictionary<string, object> ToDiscoveryMap()
        {
            var map = new Dictionary<string, object>();
            map["account"] = Account;
            map["serverUrl"] = ServerUrl;
            map["hostDeviceId"] = HostDeviceId;
            map["hostName"] = HostName;
            map["hostPublicKey"] = HostPublicKey;
            return map;
        }

        public Dictionary<string, object> ToPublicMap()
        {
            Dictionary<string, object> map = ToDiscoveryMap();
            map["hasFreshToken"] = FreshAccessToken.Length > 0;
            map["sourcePath"] = SourcePath;
            return map;
        }

        public Dictionary<string, object> ToHostMap()
        {
            var map = new Dictionary<string, object>();
            map["deviceId"] = HostDeviceId;
            map["name"] = HostName;
            map["platform"] = HostPlatform;
            map["clientVersion"] = HostClientVersion;
            map["publicKey"] = HostPublicKey;
            return map;
        }

        public static List<RemotePluginAccount> FindAll()
        {
            var roots = new List<string>();
            try
            {
                string home = Environment.GetEnvironmentVariable("DSH_HOME");
                if (string.IsNullOrEmpty(home))
                {
                    home = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.UserProfile), ".dsh");
                }
                AddRoot(roots, Path.Combine(home, "ds-harness-remote"));
                AddRoot(roots, Path.Combine(home, "remote"));
                string explicitRoot = Environment.GetEnvironmentVariable("DSH_REMOTE_HOME");
                if (!string.IsNullOrEmpty(explicitRoot)) AddRoot(roots, explicitRoot);
            }
            catch { }
            var result = new List<RemotePluginAccount>();
            var seen = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
            foreach (string root in roots)
            {
                try
                {
                    if (!Directory.Exists(root)) continue;
                    var directories = new List<string>();
                    string servers = Path.Combine(root, "servers");
                    if (Directory.Exists(servers))
                    {
                        foreach (string scope in Directory.GetDirectories(servers)) directories.Add(scope);
                    }
                    else
                    {
                        directories.Add(root);
                    }
                    foreach (string scope in directories)
                    {
                        string hostDir = Path.Combine(scope, "host");
                        if (!Directory.Exists(hostDir)) hostDir = scope;
                        RemotePluginAccount account = ReadAccount(root, scope, hostDir);
                        if (account == null) continue;
                        string key = account.HostDeviceId + "|" + account.ServerUrl;
                        if (seen.Add(key)) result.Add(account);
                    }
                }
                catch { }
            }
            result.Sort(delegate (RemotePluginAccount a, RemotePluginAccount b)
            {
                long at = File.Exists(a.SourcePath) ? File.GetLastWriteTimeUtc(a.SourcePath).Ticks : 0;
                long bt = File.Exists(b.SourcePath) ? File.GetLastWriteTimeUtc(b.SourcePath).Ticks : 0;
                return bt.CompareTo(at);
            });
            return result;
        }

        private static void AddRoot(List<string> roots, string path)
        {
            if (!string.IsNullOrEmpty(path) && !roots.Contains(path)) roots.Add(path);
        }

        private static RemotePluginAccount ReadAccount(string root, string scope, string hostDir)
        {
            try
            {
                string devicePath = Path.Combine(hostDir, "device.json");
                string credPath = Path.Combine(hostDir, "server-credentials.json");
                if (!File.Exists(devicePath) || !File.Exists(credPath)) return null;
                var device = ReadJson(devicePath);
                var cred = ReadJson(credPath);
                if (device == null || cred == null) return null;
                var account = new RemotePluginAccount();
                account.HostDeviceId = RemoteHandoffHost.Text(device, "deviceId");
                account.HostName = RemoteHandoffHost.Text(device, "name");
                account.HostPublicKey = RemoteHandoffHost.Text(device, "publicKey");
                account.ServerUrl = RemoteHandoffHost.Text(cred, "serverUrl").TrimEnd('/');
                account.Account = RemoteHandoffHost.Text(cred, "account");
                account.SourcePath = credPath;
                if (account.HostDeviceId.Length == 0 || account.ServerUrl.Length == 0) return null;
                long now = (long)(DateTime.UtcNow - new DateTime(1970, 1, 1, 0, 0, 0, DateTimeKind.Utc)).TotalMilliseconds;
                if (RemoteHandoffHost.Long(cred, "accessTokenExpiresAt") > now + 30000)
                {
                    account.FreshAccessToken = RemoteHandoffHost.Text(cred, "accessToken");
                    account.HostPlatform = "win32";
                    account.HostClientVersion = "1.0.0";
                    return account;
                }
                string clientDir = Path.Combine(scope, "client");
                string clientCredPath = Path.Combine(clientDir, "server-credentials.json");
                if (File.Exists(clientCredPath))
                {
                    var clientCred = ReadJson(clientCredPath);
                    if (clientCred != null
                        && RemoteHandoffHost.Text(clientCred, "serverUrl").TrimEnd('/') == account.ServerUrl
                        && RemoteHandoffHost.Long(clientCred, "accessTokenExpiresAt") > now + 30000)
                    {
                        account.FreshAccessToken = RemoteHandoffHost.Text(clientCred, "accessToken");
                    }
                }
                account.HostPlatform = "win32";
                account.HostClientVersion = "1.0.0";
                return account;
            }
            catch { return null; }
        }

        internal static Dictionary<string, object> ReadJson(string path)
        {
            try
            {
                var serializer = new JavaScriptSerializer();
                serializer.MaxJsonLength = 8 * 1024 * 1024;
                return serializer.DeserializeObject(File.ReadAllText(path, Encoding.UTF8)) as Dictionary<string, object>;
            }
            catch { return null; }
        }
    }
}
