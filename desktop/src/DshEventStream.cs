using System;
using System.Collections.Generic;
using System.IO;
using System.Net.WebSockets;
using System.Text;
using System.Threading;
using System.Threading.Tasks;
using System.Web.Script.Serialization;

namespace DshRelay
{
    /// <summary>
    /// 到 DSH 的 `$events` 长连（`/api/remote.mux`）。
    ///
    /// **为什么必须有它**：DSH 的提问有两条通道，投影里只登记「已超时挂起」（continued）
    /// 的那一类；**前台仍在等待（open）的提问只经这条 WebSocket 下发，不带 callId**。
    /// 早期桌面版中继完全没有事件流，于是「AI 在电脑上问你一个问题、你去手表上看」
    /// 永远看不到——这不是显示问题，是数据根本没到手表。实测确认：
    /// 新客户端接入时 DSH 会**重放所有待处理事件**，所以中继启动得比提问晚也能拿到。
    ///
    /// 帧的形状（实测）：
    ///   {"type":"item","streamId":"ev","value":{"type":"ready","clientId":"..."}}
    ///   {"type":"item","streamId":"ev","value":{"type":"waterfall","event":"user-questions/request",
    ///     "eventId":"...","agentId":"<sessionId>","request":{"questions":[...]}}}
    /// 回答时用同一 clientId 调 `$events/result` 回填。
    ///
    /// 断线必须自动重连并重放 open 帧：否则 DSH 重启一次，提问通道就永久失效。
    /// </summary>
    public class DshEventStream
    {
        private readonly Func<DshClient> client;
        private readonly Action<Dictionary<string, object>> onFrame;
        private readonly Action<string> log;
        private readonly object gate = new object();

        private ClientWebSocket socket;
        private Thread readThread;
        private volatile bool closed;
        private int reconnectDelayMs = 1000;

        /// <summary>当前连接的 clientId；回填 waterfall 结果时必须用它。</summary>
        public string ClientId { get; private set; }

        /// <summary>事件流是否就绪（拿到 ready 帧之后）。</summary>
        public bool Ready
        {
            get { lock (gate) { return ClientId != null && ClientId.Length > 0; } }
        }

        /// <param name="client">取当前 DSH 客户端的委托；DSH 重启换端口后要拿到新的那个。</param>
        /// <param name="onFrame">收到业务帧（ready 之外的 value）时回调。</param>
        public DshEventStream(Func<DshClient> client, Action<Dictionary<string, object>> onFrame, Action<string> log)
        {
            this.client = client;
            this.onFrame = onFrame;
            this.log = log ?? delegate { };
        }

        public void Start()
        {
            closed = false;
            readThread = new Thread(Loop);
            readThread.IsBackground = true;
            readThread.Name = "dsh-events";
            readThread.Start();
        }

        public void Stop()
        {
            closed = true;
            ClientWebSocket current;
            lock (gate) { current = socket; socket = null; ClientId = null; }
            if (current != null)
            {
                try { current.Abort(); } catch { }
                try { current.Dispose(); } catch { }
            }
        }

        /// <summary>
        /// 主动重连一次。
        ///
        /// 用于「确实漏了提问」的兜底：DSH 在新客户端接入时会重放所有待处理事件，
        /// 所以重连本身就是一次补齐机会。**不能频繁调用**——每次重连都换 clientId，
        /// 正在等待回答的提问会随之失效。
        /// </summary>
        public void Refresh()
        {
            ClientWebSocket current;
            lock (gate) { current = socket; socket = null; ClientId = null; }
            if (current != null)
            {
                try { current.Abort(); } catch { }
                try { current.Dispose(); } catch { }
            }
            // 读线程退出后会走重连逻辑，这里不再单独建连。
        }

        private void Loop()
        {
            while (!closed)
            {
                try
                {
                    ConnectAndRead();
                }
                catch (Exception error)
                {
                    if (closed) return;
                    log("事件流中断：" + Message(error));
                }
                lock (gate) { ClientId = null; socket = null; }
                if (closed) return;
                Thread.Sleep(reconnectDelayMs);
                reconnectDelayMs = Math.Min(reconnectDelayMs * 2, 15000);
            }
        }

        private static string Message(Exception error)
        {
            Exception current = error;
            while (current.InnerException != null) current = current.InnerException;
            return current.Message;
        }

        private void ConnectAndRead()
        {
            DshClient dsh = client();
            if (dsh == null) throw new InvalidOperationException("DSH 客户端尚未就绪");

            var fresh = new ClientWebSocket();
            fresh.Options.SetRequestHeader("Cookie", dsh.CookieHeader());
            // 头部缓冲要够：DSH 的握手响应里带了完整的 cookies。
            fresh.Options.KeepAliveInterval = TimeSpan.FromSeconds(20);

            string url = "ws://127.0.0.1:" + dsh.Port + "/api/remote.mux";
            using (var timeout = new CancellationTokenSource(15000))
            {
                fresh.ConnectAsync(new Uri(url), timeout.Token).Wait();
            }
            lock (gate) { socket = fresh; }
            reconnectDelayMs = 1000;
            log("事件流已连接");

            // 登记 $events 流：DSH 用 open 帧声明「我要收哪一路」。
            SendOpen(fresh);

            var buffer = new byte[64 * 1024];
            var pending = new MemoryStream();
            while (!closed && fresh.State == WebSocketState.Open)
            {
                Task<WebSocketReceiveResult> task = fresh.ReceiveAsync(new ArraySegment<byte>(buffer), CancellationToken.None);
                if (!task.Wait(30000))
                {
                    // 读超时：连接可能已经半死。发一个空帧探活，失败就重连。
                    if (fresh.State != WebSocketState.Open) break;
                    continue;
                }
                WebSocketReceiveResult result = task.Result;
                if (result.MessageType == WebSocketMessageType.Close) break;
                pending.Write(buffer, 0, result.Count);
                if (!result.EndOfMessage) continue;
                // 一条消息可能被拆成多个分片：只有 EndOfMessage 才解析。
                string text = Encoding.UTF8.GetString(pending.ToArray());
                pending.SetLength(0);
                Handle(text);
            }
            try { fresh.Abort(); } catch { }
        }

        private void SendOpen(ClientWebSocket target)
        {
            var frame = new Dictionary<string, object>();
            frame["type"] = "open";
            frame["streamId"] = "ev";
            frame["endpoint"] = "$events";
            var payload = new Dictionary<string, object>();
            payload["args"] = new Dictionary<string, object>();
            frame["payload"] = payload;
            byte[] bytes = Encoding.UTF8.GetBytes(Serializer.Serialize(frame));
            target.SendAsync(new ArraySegment<byte>(bytes), WebSocketMessageType.Text, true, CancellationToken.None).Wait(5000);
        }

        private static readonly JavaScriptSerializer Serializer = new JavaScriptSerializer();

        private void Handle(string text)
        {
            Dictionary<string, object> frame;
            try { frame = Serializer.DeserializeObject(text) as Dictionary<string, object>; }
            catch { return; }
            if (frame == null) return;

            string type = Convert.ToString(frame.ContainsKey("type") ? frame["type"] : "");
            if (type == "item")
            {
                var value = frame.ContainsKey("value") ? frame["value"] as Dictionary<string, object> : null;
                if (value == null) return;
                string valueType = Convert.ToString(value.ContainsKey("type") ? value["type"] : "");
                if (valueType == "ready")
                {
                    string clientId = Convert.ToString(value.ContainsKey("clientId") ? value["clientId"] : "");
                    lock (gate) { ClientId = clientId; }
                    log("事件流就绪，clientId=" + clientId);
                    return;
                }
                try { onFrame(value); }
                catch (Exception error) { log("处理事件帧失败：" + error.Message); }
                return;
            }
            if (type == "end" || type == "error")
            {
                log("事件流被对端结束（" + type + "）");
            }
        }

        /// <summary>
        /// 回填一个 waterfall 事件的结果（应答仍在等待中的提问 / 审批）。
        ///
        /// DSH 只按 clientId + eventId 关联，因此必须用**同一条流**的 clientId。
        /// </summary>
        public bool Resolve(string eventId, object value)
        {
            string clientId;
            lock (gate) { clientId = ClientId; }
            if (string.IsNullOrEmpty(clientId)) throw new DshException("events-not-ready", "事件流尚未就绪，无法回填结果");
            var args = new Dictionary<string, object>();
            args["clientId"] = clientId;
            args["eventId"] = eventId;
            var outcome = new Dictionary<string, object>();
            outcome["kind"] = "result";
            outcome["value"] = value;
            args["outcome"] = outcome;
            client().Rpc("$events/result", args);
            return true;
        }
    }
}
