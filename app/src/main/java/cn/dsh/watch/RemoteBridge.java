package cn.dsh.watch;

import cn.dsh.remote.Bytes;
import cn.dsh.remote.RemoteAccount;
import cn.dsh.remote.RemoteConnection;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 把「中继接口」翻译成 DSH 原生 RPC，让界面代码不必区分设备类型。
 *
 * 为什么不直接在界面里调 DSH RPC：中继那套接口（/api/sessions、/api/session 等）
 * 已经把会话列表压成了手表能直接渲染的结构，界面三十余处调用都按那个形状写。
 * 这里复刻同一份整形逻辑，两种设备就共用全部界面代码。
 */
final class RemoteBridge {
    private final RemoteAccount account;
    private final String hostDeviceId;
    private final String hostPublicKey;
    private final String serverUrl;
    private final String deviceLabel;
    private final String clientVersion;

    private volatile RemoteConnection connection;
    private volatile Object channel;
    private volatile JSONObject restoredSession;
    final SessionFeed feed = new SessionFeed();
    private final java.util.concurrent.atomic.AtomicLong pageEpoch = new java.util.concurrent.atomic.AtomicLong();
    private volatile List<JSONObject> knownSessions;
    void restoreSession(JSONObject snapshot) { restoredSession = snapshot; }
    private final Object lock = new Object();
    private String lastError = "";
    private final Object eventLock = new Object();
    private final Map<String, JSONObject> eventQuestions = new LinkedHashMap<String, JSONObject>();
    private final Map<String, JSONObject> eventApprovals = new LinkedHashMap<String, JSONObject>();
    private final Map<String, TerminalRecord> terminals = new LinkedHashMap<String, TerminalRecord>();
    private String eventStreamId = "";
    private String eventClientId = "";
    private final Map<String, Set<String>> knownFiles = new HashMap<String, Set<String>>();
    /** 工作区基线临时流；创建会话需要 workspaceId，而 remote 插件只放行 workspace/follow。 */
    private final Object workspaceLock = new Object();
    private final Object workspaceFetchLock = new Object();
    private String workspaceStreamId = "";
    private JSONObject workspaceBaseline;

    /** 会话列表缓存：session/list 一次约 1MB，任何界面刷新都不该重复拉。 */
    private volatile List<JSONObject> sessionCache;
    private long sessionCacheAt;
    private static final long SESSION_CACHE_MS = 6_000;
    /** 旧中继同样每批只取 40 条；一次取太多会让手表一次拉回数 MB 并占满传输并发。 */
    private static final int MAX_PAGE_MESSAGES = 40;
    private static final int MAX_PAGE_CACHE = 4;
    /**
     * 会话页很大，按「会话 + 翻页游标 + 投影序号」缓存。
     * 4 秒刷新先问便宜的 projections，序号没变就不重拉整页；
     * 同一时刻只允许一个分页请求，避免触发插件的并发传输上限。
     */
    private final Object sessionPageLock = new Object();
    private final Map<String, JSONObject> sessionPageCache =
            new LinkedHashMap<String, JSONObject>(8, 0.75f, true);

    RemoteBridge(RemoteAccount account, String hostDeviceId, String hostPublicKey,
                 String serverUrl, String deviceLabel, String clientVersion) {
        this.account = account;
        this.hostDeviceId = hostDeviceId;
        this.hostPublicKey = hostPublicKey;
        this.serverUrl = serverUrl;
        this.deviceLabel = deviceLabel;
        this.clientVersion = clientVersion;
    }

    boolean isAvailable() {
        RemoteConnection current = connection;
        return current != null && current.isReady();
    }

    String lastError() {
        return lastError;
    }

    /** 建立（或复用）连接。 */
    void connect() throws Exception {
        synchronized (lock) {
            if (connection != null && connection.isReady()) return;
            closeQuietly();
            String token = account.ensureAccessToken();
            try {
                openConnection(token);
            } catch (Exception error) {
                String message = error.getMessage() == null ? "" : error.getMessage();
                String refresh = account.refreshTokenValue();
                if (message.contains("AUTH_INVALID") && refresh != null && !refresh.isEmpty()) {
                    // 设备时钟偏慢或服务端提前吊销 access token 时，刷新一次再连。
                    closeQuietly();
                    account.refresh();
                    openConnection(account.accessToken());
                } else {
                    throw error;
                }
            }
            lastError = "";
            invalidateSessionPages();
            RemoteConnection active = connection;
            new Thread(() -> {
                if (active == connection) openEventStream();
            }, "remote-events").start();
        }
    }

    private void openConnection(String token) throws Exception {
        Object ticket = new Object();
        channel = ticket;
        connection = new RemoteConnection(serverUrl, account.deviceId(),
                account.localPrivateKey(), account.localPublicKey(),
                hostDeviceId, hostPublicKey, token, clientVersion,
                new RemoteConnection.Callback() {
                    @Override public void onReady() { }
                    @Override public void onEvent(JSONObject message) { if (channel == ticket) handleEvent(message); }
                    @Override public void onClosed(String reason, boolean retryable) {
                        if (channel != ticket) return;
                        lastError = reason;
                        sessionCache = null;
                        invalidateSessionPages();
                        clearEventState();
                        clearTerminals();
                    }
                    @Override public void onProgress(String stage) { }
                });
        try {
            connection.connect(24_000L);
        } catch (Exception error) {
            if (channel == ticket) closeQuietly();
            throw error;
        }
    }

    void closeQuietly() {
        channel = null;
        RemoteConnection current = connection;
        connection = null;
        sessionCache = null;
        invalidateSessionPages();
        clearEventState();
        clearTerminals();
        if (current != null) {
            try {
                current.close();
            } catch (Exception ignored) {
                // 关闭阶段的失败无需上报。
            }
        }
    }

    private void clearEventState() {
        feed.reset();
        synchronized (eventLock) {
            eventStreamId = "";
            eventClientId = "";
            eventQuestions.clear();
            eventApprovals.clear();
        }
        synchronized (workspaceLock) {
            workspaceStreamId = "";
            workspaceBaseline = null;
            workspaceLock.notifyAll();
        }
    }

    private void clearTerminals() {
        synchronized (terminals) {
            terminals.clear();
        }
    }

    // ===== 接口分发 =====

    /**
     * 执行一次「中继接口等价」的调用。
     *
     * @param method GET 或 POST
     * @param path   中继的路径，例如 /api/sessions
     * @param query  查询串（已解码的键值对文本，可为空）
     * @param body   POST 的 JSON 体，可为 null
     */
    JSONObject request(String method, String path, String query, JSONObject body) throws Exception {
        if (path.equals("/api/documents") && "close".equals(body.optString("action"))) return documents(body);
        Map<String, String> params = parseQuery(query);
        boolean prompt = "/api/send".equals(path) && body != null;
        if (prompt && body.optString("requestId").isEmpty())
            body.put("requestId", java.util.UUID.randomUUID().toString());
        RemoteConnection attempted = connection;
        try {
            ensureConnected();
            attempted = connection;
            return dispatch(path, params, body);
        } catch (java.io.IOException error) {
            // 只允许读请求及携带同一收件箱编号的消息在断线后重试。
            if (!"GET".equalsIgnoreCase(method) && !prompt) throw error;
            synchronized (lock) {
                if (connection == attempted) closeQuietly();
            }
            ensureConnected();
            return dispatch(path, params, body);
        }
    }

    private JSONObject dispatch(String path, Map<String, String> params, JSONObject body) throws Exception {
        if (path.equals("/api/status")) return statusResponse();
        if (path.equals("/api/sessions")) return sessionsResponse("1".equals(value(params, "all")));
        if (path.equals("/api/workspaces")) return workspacesResponse();
        if (path.equals("/api/session")) return sessionResponse(params);
        if (path.equals("/api/timeline")) {
            JSONObject state = readProjection(value(params, "id"));
            JSONObject values = state.optJSONObject("values");
            JSONObject timeline = values == null ? null : values.optJSONObject("timeline");
            return new JSONObject().put("ok", true).put("timeline", timeline);
        }
        if (path.equals("/api/subagents")) return subagentsResponse(params);
        if (path.equals("/api/models")) return modelsResponse();
        if (path.equals("/api/modes")) return modesResponse();
        if (path.equals("/api/permissions")) return permissionsResponse();
        if (path.equals("/api/send")) return sendResponse(body);
        if (path.equals("/api/cancel")) return cancelResponse(body);
        if (path.equals("/api/create")) return createResponse(body);
        if (path.equals("/api/answer")) return answerResponse(body);
        if (path.equals("/api/approvals")) return approvalsResponse();
        if (path.equals("/api/approval")) return approvalDecisionResponse(body);
        if (path.equals("/api/session/rename")) return renameResponse(body);
        if (path.equals("/api/session/queue")) return queueResponse(body);
        if (path.equals("/api/session/mode")) return selectModeResponse(body);
        if (path.equals("/api/session/permission")) return selectPermissionResponse(body);
        if (path.equals("/api/model")) return selectModelResponse(body);
        if (path.equals("/api/files")) return filesResponse(params);
        if (path.equals("/api/documents")) return documents(body);
        if (path.equals("/api/file")) return fileResponse(params);
        if (path.equals("/api/terminals")) return terminalsResponse(params);
        if (path.equals("/api/terminal")) return terminalAction(body);
        if (path.equals("/api/terminal/output")) return terminalOutput(params);
        throw new RemoteConnection.RemoteException("NOT_SUPPORTED",
                "远程通道暂不支持该接口：" + path);
    }

    private void ensureConnected() throws Exception {
        if (!isAvailable()) connect();
    }

    private static Map<String, String> parseQuery(String query) {
        Map<String, String> out = new HashMap<String, String>();
        if (query == null || query.isEmpty()) return out;
        for (String pair : query.split("&")) {
            if (pair.isEmpty()) continue;
            int eq = pair.indexOf('=');
            if (eq < 0) {
                out.put(decode(pair), "");
            } else {
                out.put(decode(pair.substring(0, eq)), decode(pair.substring(eq + 1)));
            }
        }
        return out;
    }

    private static String decode(String value) {
        try {
            return java.net.URLDecoder.decode(value, "UTF-8");
        } catch (Exception error) {
            return value;
        }
    }

    // ===== 各接口实现 =====

    private JSONObject statusResponse() throws Exception {
        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("service", "dsh-remote");
        out.put("name", deviceLabel);
        out.put("version", 2);
        out.put("needsPairing", false);
        out.put("remote", true);
        out.put("uptimeMs", 0L);
        return out;
    }

    private JSONObject sessionsResponse(boolean expanded) throws Exception {
        List<JSONObject> all = sessionIndex();
        Map<String, int[]> childCounts = new HashMap<String, int[]>();
        for (JSONObject item : all) {
            if (!item.optBoolean("subagent", false)) continue;
            String parent = item.optString("parentId", "");
            if (parent.isEmpty()) continue;
            int[] counts = childCounts.get(parent);
            if (counts == null) { counts = new int[2]; childCounts.put(parent, counts); }
            counts[0]++;
            if (item.optBoolean("running", false)) counts[1]++;
        }
        JSONArray sessions = new JSONArray();
        List<JSONObject> visible = new ArrayList<JSONObject>();
        Set<String> recent = new java.util.LinkedHashSet<>();
        boolean more = false;
        for (JSONObject item : all) {
            if (item.optBoolean("subagent", false)) continue;
            String workspace = item.optString("projectPath").replace('\\', '/').toLowerCase(java.util.Locale.ROOT);
            if (!expanded && recent.size() == 5 && !recent.contains(workspace)) {
                more = true;
                continue;
            }
            recent.add(workspace);
            int[] counts = childCounts.get(item.optString("id", ""));
            if (counts != null) {
                item.put("subagentCount", counts[0]);
                item.put("subagentRunning", counts[1]);
            }
            sessions.put(item);
            visible.add(item);
        }
        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("sessions", sessions);
        out.put("hasMoreProjects", more);
        out.put("projects", groupByProject(sessions));
        out.put("pending", pendingList(visible));
        return out;
    }

    private JSONArray pendingList(List<JSONObject> sessions) {
        JSONArray pending = new JSONArray();
        Set<String> seen = new HashSet<String>();
        for (JSONObject session : sessions) {
            JSONObject question = session.optJSONObject("question");
            if (question == null) continue;
            String sessionId = session.optString("id", "");
            String title = session.optString("title", "");
            JSONObject ask = askFor(sessionId, title, question, 0L);
            if (ask == null) continue;
            if (ask.optString("eventId", "").isEmpty()) {
                String resolvedEvent = eventIdForCall(ask.optString("callId", ""));
                if (!resolvedEvent.isEmpty()) {
                    try { ask.put("eventId", resolvedEvent); } catch (Exception ignored) { }
                }
            }
            String key = ask.optString("eventId", "");
            if (key.isEmpty()) key = ask.optString("callId", "");
            if (!key.isEmpty() && seen.add(key)) pending.put(ask);
        }
        synchronized (eventLock) {
            for (JSONObject record : eventQuestions.values()) {
                String sessionId = record.optString("sessionId", "");
                String eventId = record.optString("eventId", "");
                if (!seen.add(eventId)) continue;
                String title = "";
                for (JSONObject session : sessions) {
                    if (sessionId.equals(session.optString("id", ""))) {
                        title = session.optString("title", "");
                        break;
                    }
                }
                JSONObject ask = askFor(sessionId, title, record, 0L);
                if (ask != null) pending.put(ask);
            }
        }
        return pending;
    }

    private JSONObject askFor(String sessionId, String title, JSONObject record, long fallbackAt) {
        if (record == null) return null;
        String callId = record.optString("callId", "");
        String eventId = record.optString("eventId", "");
        if (callId.isEmpty()) callId = eventId;
        JSONArray questions = compactQuestions(record.optJSONArray("questions"));
        if (callId.isEmpty() || questions.length() == 0) return null;
        JSONObject ask = new JSONObject();
        try {
            ask.put("sessionId", sessionId);
            ask.put("sessionTitle", title == null ? "" : title);
            ask.put("callId", callId);
            ask.put("eventId", eventId);
            ask.put("state", record.optString("state", "open"));
            ask.put("questions", questions);
            long at = record.optLong("at", fallbackAt);
            if (at > 0) ask.put("at", at);
        } catch (Exception ignored) { }
        return ask;
    }

    private static JSONArray compactQuestions(JSONArray raw) {
        JSONArray out = new JSONArray();
        if (raw == null) return out;
        for (int i = 0; i < raw.length(); i++) {
            JSONObject entry = raw.optJSONObject(i);
            if (entry == null) continue;
            JSONObject item = new JSONObject();
            try {
                item.put("id", entry.optString("id", ""));
                item.put("header", ApiText(entry, "header"));
                item.put("question", ApiText(entry, "question"));
                item.put("multiSelect", entry.optBoolean("multiSelect", false));
                JSONArray rawOptions = entry.optJSONArray("options");
                JSONArray options = new JSONArray();
                if (rawOptions != null) {
                    for (int j = 0; j < rawOptions.length(); j++) {
                        JSONObject option = rawOptions.optJSONObject(j);
                        if (option == null) continue;
                        String label = ApiText(option, "label");
                        if (label.isEmpty()) continue;
                        JSONObject normalized = new JSONObject();
                        normalized.put("label", label);
                        normalized.put("description", ApiText(option, "description"));
                        options.put(normalized);
                    }
                }
                item.put("options", options);
            } catch (Exception ignored) { }
            out.put(item);
        }
        return out;
    }

    private static String ApiText(JSONObject object, String key) {
        String value = object.optString(key, "");
        return value == null ? "" : value;
    }

    private JSONObject workspacesResponse() throws Exception {
        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("workspaces", normalizedWorkspaces());
        return out;
    }

    private JSONArray normalizedWorkspaces() throws Exception {
        JSONArray out = new JSONArray();
        JSONObject baseline = loadWorkspaceBaseline();
        JSONArray items = baseline.optJSONArray("items");
        if (items == null) return out;
        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item == null) continue;
            JSONObject normalized = normalizeWorkspace(item);
            if (!normalized.optString("id", "").isEmpty()) out.put(normalized);
        }
        return out;
    }

    /**
     * 读取工作区列表。
     *
     * remote 插件没有放行 workspace/list，但放行了 workspace/follow 流；打开一条临时流，
     * 拿到第一帧完整 baseline 后立即关闭，避免为了新建会话再维护一条常驻流。
     */
    private JSONObject loadWorkspaceBaseline() throws Exception {
        synchronized (workspaceFetchLock) {
            RemoteConnection current = connection;
            if (current == null || !current.isReady()) throw new java.io.IOException("尚未连接电脑");
            String streamId = "ws-" + java.util.UUID.randomUUID().toString();
            synchronized (workspaceLock) {
                workspaceStreamId = streamId;
                workspaceBaseline = null;
            }
            boolean opened = false;
            try {
                JSONObject args = new JSONObject();
                JSONObject payload = new JSONObject();
                payload.put("args", args);
                JSONObject params = new JSONObject();
                params.put("streamId", streamId);
                params.put("endpoint", "workspace/follow");
                params.put("payload", payload);
                current.call("harness.remote.stream.open", params, 15_000L);
                opened = true;
                long deadline = System.currentTimeMillis() + 8_000L;
                JSONObject baseline;
                synchronized (workspaceLock) {
                    while (workspaceBaseline == null) {
                        if (connection != current || !current.isReady() || !streamId.equals(workspaceStreamId)) {
                            throw new java.io.IOException("连接已断开");
                        }
                        long remain = deadline - System.currentTimeMillis();
                        if (remain <= 0L) break;
                        workspaceLock.wait(remain);
                    }
                    baseline = workspaceBaseline;
                }
                if (baseline == null) throw new java.io.IOException("读取工作区超时");
                return baseline;
            } finally {
                synchronized (workspaceLock) {
                    if (streamId.equals(workspaceStreamId)) {
                        workspaceStreamId = "";
                        workspaceBaseline = null;
                        workspaceLock.notifyAll();
                    }
                }
                if (opened) {
                    try {
                        JSONObject close = new JSONObject();
                        close.put("streamId", streamId);
                        current.call("harness.remote.stream.close", close, 5_000L);
                    } catch (Exception ignored) {
                        // 关闭临时流失败不影响已经读到的基线。
                    }
                }
            }
        }
    }

    static JSONObject normalizeWorkspace(JSONObject item) throws Exception {
        String id = ApiText(item, "workspaceId");
        String path = ApiText(item, "path");
        String name = ApiText(item, "title");
        if (name.trim().isEmpty()) name = baseName(path);
        JSONArray sessionIds = item.optJSONArray("sessionIds");
        JSONObject out = new JSONObject();
        out.put("id", id);
        out.put("name", name);
        out.put("path", path);
        out.put("sessions", sessionIds == null ? 0 : sessionIds.length());
        return out;
    }

    /** 优先落在当前项目或最近会话所在的工作区；没有上下文时取第一个可用工作区。 */
    static JSONObject pickDefaultWorkspace(JSONArray workspaces, String wantedPath, String wantedName) {
        if (workspaces == null || workspaces.length() == 0) return null;
        if (wantedPath != null && !wantedPath.isEmpty()) {
            for (int i = 0; i < workspaces.length(); i++) {
                JSONObject item = workspaces.optJSONObject(i);
                if (item != null && wantedPath.equals(item.optString("path", ""))) return item;
            }
        }
        if (wantedName != null && !wantedName.isEmpty()) {
            for (int i = 0; i < workspaces.length(); i++) {
                JSONObject item = workspaces.optJSONObject(i);
                if (item != null && wantedName.equals(item.optString("name", ""))) return item;
            }
        }
        for (int i = 0; i < workspaces.length(); i++) {
            JSONObject item = workspaces.optJSONObject(i);
            if (item != null && item.optInt("sessions", 0) > 0) return item;
        }
        return workspaces.optJSONObject(0);
    }

    private JSONObject subagentsResponse(Map<String, String> params) throws Exception {
        String parentId = value(params, "id");
        List<JSONObject> all = sessionIndex();
        JSONArray list = new JSONArray();
        for (JSONObject item : all) {
            if (!item.optBoolean("subagent", false)) continue;
            if (!parentId.equals(item.optString("parentId", ""))) continue;
            JSONObject entry = new JSONObject();
            entry.put("id", item.optString("id", ""));
            String label = item.optString("subagentLabel", "");
            entry.put("label", label.isEmpty() ? "子任务" : label);
            entry.put("title", item.optString("title", ""));
            entry.put("mode", item.optString("subagentMode", ""));
            entry.put("state", stateOf(item));
            entry.put("running", item.optBoolean("running"));
            entry.put("settledMs", item.optLong("settledMs"));
            entry.put("active", item.optBoolean("active"));
            entry.put("completed", item.optBoolean("completed"));
            entry.put("updatedAt", item.optLong("updatedAt"));
            entry.put("turns", item.optInt("turns"));
            entry.put("steps", item.optInt("steps"));
            list.put(entry);
        }
        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("parentId", parentId);
        out.put("subagents", list);
        return out;
    }

    private JSONObject readProjection(String sessionId) throws Exception {
        JSONObject args = new JSONObject().put("request", new JSONObject().put("sessionId", sessionId));
        JSONObject result = harnessCall("session/projections", args, 15_000L);
        requireOk(result, "读取会话状态失败");
        return result.getJSONObject("value");
    }

    private JSONObject sessionResponse(Map<String, String> params) throws Exception {
        String sessionId = value(params, "id");
        if (sessionId.isEmpty()) throw new RemoteConnection.RemoteException("BAD_REQUEST", "缺少 id 参数");
        String throughText = value(params, "through");
        Long through = null;
        if (!throughText.isEmpty()) {
            try {
                through = Long.valueOf(Long.parseLong(throughText));
            } catch (NumberFormatException ignored) {
                // 非法翻页游标当作最新一页。
            }
        }
        JSONObject summary = cachedSummary(sessionId);
        if (summary == null && restoredSession != null && sessionId.equals(restoredSession.optString("id")))
            summary = restoredSession;
        JSONObject address = pageAddress(sessionId, summary);
        boolean opening = through == null && feed.start(connection, sessionId, address, 8);
        if (opening) feed.awaitSnapshot(sessionId);
        boolean useSnapshot = opening || through != null || "1".equals(value(params, "live"));
        JSONObject projection = useSnapshot ? feed.projection(sessionId) : null;
        if (projection == null && !(opening && feed.hasSnapshot(sessionId))) {
            projection = readProjection(sessionId);
            feed.rememberProjection(sessionId, projection);
        }
        JSONObject values = projection == null ? null : projection.optJSONObject("values");
        if (summary == null && values != null && values.optJSONObject("subagent") != null) {
            summary = findSession(sessionId);
            address = pageAddress(sessionId, summary);
        }
        boolean running = summary != null && summary.optBoolean("running");
        String parentId = summary == null ? "" : summary.optString("parentId", "");
        String mode = summary == null ? "" : summary.optString("subagentMode", "");
        long asOfSeq = projection == null ? 0L : projection.optLong("asOfSeq", 0L);
        if (through != null && asOfSeq > 0L && through > asOfSeq) through = asOfSeq;
        JSONObject page;
        try {
            page = loadSessionPage(sessionId, address, through, asOfSeq);
        } catch (RemoteConnection.RemoteException failure) {
            if (summary != null || !"session/agent-busy".equals(failure.code())) throw failure;
            JSONObject child = findSession(sessionId);
            if (child == null || child.optString("parentId").isEmpty()) throw failure;
            return sessionResponse(params);
        }
        JSONArray normalizedSteps = page.optJSONArray("steps");
        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("id", sessionId);
        out.put("sessionId", sessionId);
        out.put("running", feed.running(sessionId, running));
        String title = values == null ? "" : ApiText(values, "title");
        out.put("parentId", parentId);
        out.put("subagentMode", mode);

        if (title.isEmpty() && summary != null) title = summary.optString("title", "");
        out.put("title", title);
        out.put("steps", normalizedSteps);
        out.put("messages", messagesOfSteps(normalizedSteps));
        out.put("usage", normalizeUsage(values));
        out.put("statePending", projection == null);
        JSONObject question = questionFromValues(sessionId, title, values, asOfSeq);
        if (question == null) question = firstEventQuestion(sessionId, title);
        if (question != null) out.put("question", question);
        out.put("plan", normalizePlan(values));
        out.put("queue", normalizeQueue(values));
        out.put("agentPreset", values == null ? "" : ApiText(values, "agentPreset"));
        out.put("agentPresetSelectable", values != null && values.optBoolean("agentPresetSelectable", false));
        JSONObject permission = values == null ? null : values.optJSONObject("permissions");
        out.put("permissionPreset", permission == null ? "" : ApiText(permission, "currentValue"));
        JSONArray files = page.optJSONArray("files");
        if (files == null) files = new JSONArray();
        out.put("files", files);
        Set<String> allowed = new HashSet<String>();
        for (int i = 0; i < files.length(); i++) {
            JSONObject entry = files.optJSONObject(i);
            if (entry != null && !entry.optString("path", "").isEmpty()) allowed.add(entry.optString("path", ""));
        }
        synchronized (knownFiles) { knownFiles.put(sessionId, allowed); }
        out.put("beforeSeq", page.optLong("beforeSeq", 0L));
        out.put("through", page.optLong("through", asOfSeq));
        out.put("asOfSeq", asOfSeq);
        out.put("hasMore", page.optBoolean("hasMore", false));
        return out;
    }

    /**
     * 获取会话的一页记录，命中缓存时不再走 remote。
     * synchronized 让同一时刻只有一个 session/events 分块传输；排在后面的调用在
     * 前一个完成后检查缓存，同序号直接复用，避免把插件只有 2 个的响应传输槽占满。
     */
    private JSONObject loadSessionPage(String sessionId, JSONObject address, Long through, long asOfSeq)
            throws Exception {
        synchronized (sessionPageLock) {
            long epoch = pageEpoch.get();
            JSONObject value = through == null ? feed.latest(sessionId, asOfSeq) : null;
            long revision = value == null ? asOfSeq : value.optLong("through", asOfSeq);
            String cacheKey = epoch + "|" + sessionId + "|" + (through == null ? -1L : through) + "|" + revision;
            JSONObject cached = sessionPageCache.get(cacheKey);
            if (cached != null && revision > 0) return cached;
            if (value == null) {
                JSONObject request = new JSONObject().put("address", address).put("maxMessages", MAX_PAGE_MESSAGES);
                if (through != null) request.put("throughSeq", through);
                JSONObject result = harnessCall("session/events", new JSONObject().put("request", request), 60_000L);
                requireOk(result, "读取对话失败");
                value = result.optJSONObject("value");
                if (value == null || value.optJSONArray("records") == null)
                    throw new RemoteConnection.RemoteException("EMPTY_PAGE", "电脑未返回对话记录");
                if (through == null && epoch == pageEpoch.get())
                    feed.repair(sessionId, value, value.optLong("cursor", value.optLong("through", asOfSeq)));
            }

            JSONArray records = value.optJSONArray("records");
            JSONObject page = new JSONObject();
            page.put("steps", normalizeSteps(records));
            page.put("files", filesOf(records));
            page.put("beforeSeq", earliestSeqOf(records));
            page.put("through", value.optLong("cursor", value.optLong("through", asOfSeq)));
            page.put("hasMore", value.optBoolean("hasMore", false));
            sessionPageCache.put(cacheKey, page);
            while (sessionPageCache.size() > MAX_PAGE_CACHE) {
                java.util.Iterator<String> iterator = sessionPageCache.keySet().iterator();
                if (!iterator.hasNext()) break;
                iterator.next();
                iterator.remove();
            }
            return page;
        }
    }

    /** 会话内容或连接状态改变后，下一轮刷新必须重新取整页。 */
    private void invalidateSessionPages() {
        pageEpoch.incrementAndGet();
    }

    private JSONObject cachedSummary(String id) {
        List<JSONObject> items = knownSessions;
        if (items != null) for (JSONObject item : items)
            if (id.equals(item.optString("id"))) return item;
        return null;
    }

    private static JSONObject pageAddress(String id, JSONObject summary) throws Exception {
        String parent = summary == null ? "" : summary.optString("parentId");
        if (parent.isEmpty()) return new JSONObject().put("kind", "session").put("sessionId", id);
        String mode = summary.optString("subagentMode");
        return new JSONObject().put("kind", "subagent").put("parentSessionId", parent)
                .put("childSessionId", id).put("mode", mode.isEmpty() ? "continuable" : mode);
    }

    private JSONObject questionFromValues(String sessionId, String title, JSONObject values, long fallbackAt) {
        if (values == null) return null;
        JSONObject userQuestions = values.optJSONObject("userQuestions");
        JSONArray active = userQuestions == null ? null : userQuestions.optJSONArray("active");
        if (active == null || active.length() == 0) return null;
        JSONObject first = active.optJSONObject(0);
        if (first == null) return null;
        String callId = ApiText(first, "callId");
        JSONObject record = new JSONObject();
        try {
            record.put("sessionId", sessionId);
            record.put("callId", callId);
            record.put("eventId", eventIdForCall(callId));
            record.put("state", ApiText(first, "state").isEmpty() ? "open" : ApiText(first, "state"));
            record.put("questions", first.optJSONArray("questions"));
            record.put("at", fallbackAt);
        } catch (Exception ignored) { }
        return askFor(sessionId, title, record, fallbackAt);
    }

    private JSONObject firstEventQuestion(String sessionId, String title) {
        synchronized (eventLock) {
            for (JSONObject record : eventQuestions.values()) {
                if (sessionId.equals(record.optString("sessionId", ""))) {
                    JSONObject ask = askFor(sessionId, title, record, record.optLong("at", 0L));
                    if (ask != null) return ask;
                }
            }
        }
        return null;
    }

    private String eventIdForCall(String callId) {
        if (callId == null || callId.isEmpty()) return "";
        synchronized (eventLock) {
            for (JSONObject record : eventQuestions.values()) {
                if (callId.equals(record.optString("callId", "")) || callId.equals(record.optString("eventId", ""))) {
                    return record.optString("eventId", "");
                }
            }
        }
        return "";
    }

    private static long earliestSeqOf(JSONArray records) {
        long earliest = 0L;
        if (records == null) return earliest;
        for (int i = 0; i < records.length(); i++) {
            JSONObject record = records.optJSONObject(i);
            if (record == null) continue;
            JSONObject event = record.optJSONObject("event");
            if (event == null) continue;
            long seq = event.optLong("seq", 0L);
            if (seq > 0L && (earliest == 0L || seq < earliest)) earliest = seq;
        }
        return earliest;
    }

    private static JSONArray messagesOfSteps(JSONArray steps) {
        JSONArray out = new JSONArray();
        if (steps == null) return out;
        for (int i = 0; i < steps.length(); i++) {
            JSONObject item = steps.optJSONObject(i);
            if (item == null || !"message".equals(item.optString("kind", ""))) continue;
            out.put(item);
        }
        return out;
    }

    private JSONObject modelsResponse() throws Exception {
        JSONObject args = new JSONObject();
        JSONObject result = harnessCall("session/modelCatalog", args, 30_000L);
        JSONObject value = result.optJSONObject("value");
        JSONObject out = new JSONObject();
        out.put("ok", true);
        JSONArray groups = new JSONArray();
        if (value != null) {
            // Host 返回的字段名是 groups，与中继整形后的结构一致。
            JSONArray raw = value.optJSONArray("groups");
            if (raw == null) raw = value.optJSONArray("providers");
            JSONArray routable = value.optJSONArray("routableProviders");
            java.util.Set<String> allowed = new java.util.HashSet<String>();
            if (routable != null) {
                for (int i = 0; i < routable.length(); i++) allowed.add(String.valueOf(routable.opt(i)));
            }
            if (raw != null) {
                for (int i = 0; i < raw.length(); i++) {
                    JSONObject group = raw.optJSONObject(i);
                    if (group == null) continue;
                    String provider = group.optString("id", "");
                    if (provider.isEmpty()) continue;
                    if (!allowed.isEmpty() && !allowed.contains(provider)) continue;
                    JSONArray models = new JSONArray();
                    JSONArray rawModels = group.optJSONArray("models");
                    if (rawModels != null) {
                        for (int j = 0; j < rawModels.length(); j++) {
                            JSONObject model = rawModels.optJSONObject(j);
                            if (model == null) continue;
                            String id = model.optString("id", "");
                            if (id.isEmpty()) continue;
                            JSONObject item = new JSONObject();
                            item.put("id", id);
                            item.put("name", model.optString("name", "").isEmpty()
                                    ? id : model.optString("name", ""));
                            JSONArray efforts = new JSONArray();
                            JSONObject reasoning = model.optJSONObject("reasoning");
                            JSONArray rawEfforts = reasoning == null ? null : reasoning.optJSONArray("efforts");
                            if (rawEfforts != null) {
                                for (int k = 0; k < rawEfforts.length(); k++) {
                                    JSONObject effort = rawEfforts.optJSONObject(k);
                                    String effortId = effort == null
                                            ? String.valueOf(rawEfforts.opt(k)) : effort.optString("id", "");
                                    if (!effortId.isEmpty()) efforts.put(effortId);
                                }
                            }
                            item.put("efforts", efforts);
                            models.put(item);
                        }
                    }
                    if (models.length() == 0) continue;
                    JSONObject entry = new JSONObject();
                    entry.put("provider", provider);
                    entry.put("name", group.optString("name", "").isEmpty()
                            ? provider : group.optString("name", ""));
                    entry.put("models", models);
                    groups.put(entry);
                }
            }
        }
        out.put("groups", groups);
        JSONObject defaults = new JSONObject();
        if (value != null) {
            JSONObject raw = value.optJSONObject("default");
            defaults.put("provider", raw == null ? "" : raw.optString("provider", ""));
            defaults.put("model", raw == null ? "" : raw.optString("model", ""));
            defaults.put("effort", raw == null ? "" : raw.optString("reasoningEffort", ""));
        }
        out.put("default", defaults);
        return out;
    }

    static JSONObject promptRequest(JSONObject body) throws Exception {
        String session = body.optString("sessionId");
        String text = body.optString("text");
        String id = body.optString("requestId");
        if (session.isEmpty() || text.trim().isEmpty() || id.isEmpty())
            throw new RemoteConnection.RemoteException("BAD_REQUEST", "消息或会话信息不完整");
        String mode = "steer".equals(body.optString("mode")) ? "steer" : "queue";
        JSONObject request = new JSONObject().put("requestId", id)
                .put("content", new JSONArray().put(new JSONObject().put("type", "text").put("text", text)))
                .put("clientTimeZone", java.util.TimeZone.getDefault().getID());
        String parent = body.optString("parentId");
        if (parent.isEmpty()) return request.put("sessionId", session).put("mode", mode);
        if (!"continuable".equals(body.optString("subagentMode")))
            throw new RemoteConnection.RemoteException("READ_ONLY", "此子任务不能继续对话");
        return request.put("parentSessionId", parent).put("childSessionId", session)
                .put("mode", "continuable").put("delivery", mode);
    }

    private JSONObject sendResponse(JSONObject body) throws Exception {
        // 重连前后必须保留原始投递方式和请求编号。
        JSONObject request = promptRequest(body);
        String endpoint = request.has("childSessionId") ? "subagents/prompt" : "session/prompt";
        JSONObject result = harnessCall(endpoint, new JSONObject().put("request", request), 20_000L);
        requireOk(result, "电脑端拒绝了消息");
        sessionCache = null;
        invalidateSessionPages();
        JSONObject out = new JSONObject();
        out.put("ok", true);
        return out;
    }

    private JSONObject cancelResponse(JSONObject body) throws Exception {
        String sessionId = body.optString("sessionId", "");
        JSONObject args = new JSONObject();
        JSONObject request = new JSONObject();
        request.put("sessionId", sessionId);
        args.put("request", request);
        harnessCall("session/cancel", args, 30_000L);
        sessionCache = null;
        invalidateSessionPages();
        JSONObject out = new JSONObject();
        out.put("ok", true);
        return out;
    }

    private JSONObject modesResponse() throws Exception {
        JSONObject result = harnessCall("agentPresets/list", new JSONObject(), 30_000L);
        requireOk(result, "读取会话模式失败");
        JSONObject value = result.optJSONObject("value");
        JSONArray raw = value == null ? null : value.optJSONArray("presets");
        JSONArray presets = new JSONArray();
        String defaultId = "";
        if (raw != null) {
            for (int i = 0; i < raw.length(); i++) {
                JSONObject item = raw.optJSONObject(i);
                if (item == null) continue;
                JSONObject mode = normalizeMode(item);
                String id = mode.optString("id", "");
                if (id.isEmpty()) continue;
                presets.put(mode);
                if (mode.optBoolean("isDefault", false) && defaultId.isEmpty()) defaultId = id;
            }
        }
        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("presets", presets);
        out.put("defaultId", defaultId);
        return out;
    }

    private JSONObject permissionsResponse() throws Exception {
        JSONObject result = harnessCall("permissionPresets/catalog", new JSONObject(), 30_000L);
        requireOk(result, "读取权限选项失败");
        JSONObject value = result.optJSONObject("value");
        JSONArray raw = value == null ? null : value.optJSONArray("options");
        JSONArray options = new JSONArray();
        if (raw != null) {
            for (int i = 0; i < raw.length(); i++) {
                JSONObject item = raw.optJSONObject(i);
                if (item == null) continue;
                JSONObject option = normalizePermissionOption(item);
                if (!option.optString("id", "").isEmpty()) options.put(option);
            }
        }
        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("options", options);
        out.put("defaultPreset", value == null ? "" : ApiText(value, "defaultPreset"));
        return out;
    }

    private JSONObject createResponse(JSONObject body) throws Exception {
        if (body == null) body = new JSONObject();
        String workspaceId = body.optString("workspaceId", "");
        String cwd = body.optString("cwd", "");
        if (workspaceId.trim().isEmpty() && cwd.trim().isEmpty()) {
            String projectPath = body.optString("projectPath", "");
            if (!projectPath.trim().isEmpty()) {
                // 已知当前项目路径时直接交给 Host 校验，工作区列表流不可用也能创建。
                cwd = projectPath;
                body.put("cwd", cwd);
            } else {
                JSONObject chosen = pickDefaultWorkspace(normalizedWorkspaces(),
                        "", body.optString("project", ""));
                if (chosen == null) {
                    throw new RemoteConnection.RemoteException("NO_WORKSPACE",
                            "电脑端还没有可用工作区，请先在电脑上打开一个工作区");
                }
                workspaceId = chosen.optString("id", "");
            }
        }
        JSONObject args = new JSONObject();
        args.put("request", buildCreateRequest(body, workspaceId));
        JSONObject result = harnessCall("session/create", args, 30_000L);
        requireOk(result, "新建会话失败");
        JSONObject value = result.optJSONObject("value");
        String sessionId = value == null ? "" : value.optString("sessionId", "");
        if (sessionId.isEmpty()) {
            throw new RemoteConnection.RemoteException("CREATE_FAILED", "电脑端没有返回会话 id");
        }
        sessionCache = null;
        invalidateSessionPages();
        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("sessionId", sessionId);
        String agentPreset = value.optString("agentPreset", "");
        if (!agentPreset.isEmpty()) out.put("agentPreset", agentPreset);
        String permissionPreset = body.optString("permissionPreset", "");
        if (!permissionPreset.isEmpty()) {
            try {
                JSONObject applied = applyPermissionPreset(sessionId, permissionPreset);
                out.put("permissionPreset", applied.optString("preset", permissionPreset));
            } catch (Exception error) {
                String message = error.getMessage() == null ? "未知错误" : error.getMessage();
                out.put("warning", "会话已创建，但权限设置失败：" + message);
            }
        }
        return out;
    }

    private JSONObject selectModeResponse(JSONObject body) throws Exception {
        String sessionId = body == null ? "" : body.optString("id", "");
        String preset = body == null ? "" : body.optString("preset", "");
        JSONObject args = buildModeSelectArgs(sessionId, preset);
        JSONObject result = harnessCall("agentPresets/select", args, 30_000L);
        requireOk(result, "切换模式失败");
        String committed = result.optString("value", "");
        if (committed.isEmpty()) committed = preset;
        sessionCache = null;
        invalidateSessionPages();
        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("preset", committed);
        return out;
    }

    private JSONObject selectPermissionResponse(JSONObject body) throws Exception {
        String sessionId = body == null ? "" : body.optString("id", "");
        String preset = body == null ? "" : body.optString("preset", "");
        JSONObject out = applyPermissionPreset(sessionId, preset);
        sessionCache = null;
        invalidateSessionPages();
        return out;
    }

    /**
     * 当前会话切换权限。remote 插件没有放行 permissionPresets/set，
     * 但放行了 DSH 原生命令入口，与 Web 端一样通过 /permission 执行。
     */
    private JSONObject applyPermissionPreset(String sessionId, String preset) throws Exception {
        JSONObject args = buildPermissionArgs(sessionId, preset);
        JSONObject result = harnessCall("commands/execute", args, 30_000L);
        return parsePermissionExecution(result, preset);
    }

    static JSONObject parsePermissionExecution(JSONObject result, String preset) throws Exception {
        requireOk(result, "切换权限失败");
        JSONObject value = result.optJSONObject("value");
        if (value == null) {
            throw new RemoteConnection.RemoteException("PERMISSION_UNAVAILABLE",
                    "电脑端没有提供 /permission 命令");
        }
        JSONObject outcome = value.optJSONObject("result");
        if (outcome == null) {
            throw new RemoteConnection.RemoteException("PERMISSION_FAILED", "电脑端没有返回权限切换结果");
        }
        if (!"success".equals(outcome.optString("kind", ""))) {
            String text = outcome.optString("text", "切换权限失败");
            throw new RemoteConnection.RemoteException("PERMISSION_REJECTED", text);
        }
        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("preset", preset);
        String text = outcome.optString("text", "");
        if (!text.isEmpty()) out.put("message", text);
        return out;
    }

    static JSONObject buildCreateRequest(JSONObject body, String fallbackWorkspaceId) throws Exception {
        JSONObject request = new JSONObject();
        String workspaceId = body == null ? "" : body.optString("workspaceId", "");
        String cwd = body == null ? "" : body.optString("cwd", "");
        if (!workspaceId.trim().isEmpty()) request.put("workspaceId", workspaceId);
        else if (!cwd.trim().isEmpty()) request.put("cwd", cwd);
        else if (fallbackWorkspaceId != null && !fallbackWorkspaceId.trim().isEmpty()) {
            request.put("workspaceId", fallbackWorkspaceId);
        }
        String agentPreset = body == null ? "" : body.optString("agentPreset", "");
        if (!agentPreset.trim().isEmpty()) request.put("agentPreset", agentPreset);
        return request;
    }

    static JSONObject buildModeSelectArgs(String sessionId, String preset) throws Exception {
        if (sessionId == null || sessionId.trim().isEmpty()
                || preset == null || preset.trim().isEmpty()) {
            throw new RemoteConnection.RemoteException("BAD_REQUEST", "缺少会话或模式");
        }
        JSONObject args = new JSONObject();
        args.put("agentId", sessionId);
        args.put("agentPreset", preset);
        return args;
    }

    static JSONObject buildPermissionArgs(String sessionId, String preset) throws Exception {
        if (sessionId == null || sessionId.trim().isEmpty()
                || preset == null || preset.trim().isEmpty()) {
            throw new RemoteConnection.RemoteException("BAD_REQUEST", "缺少会话或权限");
        }
        if (preset.indexOf('\n') >= 0 || preset.indexOf('\r') >= 0) {
            throw new RemoteConnection.RemoteException("BAD_REQUEST", "权限名称不合法");
        }
        JSONObject args = new JSONObject();
        args.put("agentId", sessionId);
        args.put("line", "/permission " + preset);
        return args;
    }

    static JSONObject normalizeMode(JSONObject item) throws Exception {
        String id = ApiText(item, "id");
        String name = ApiText(item, "name");
        String description = ApiText(item, "description");
        if (name.trim().isEmpty()) name = modeName(id);
        if (description.trim().isEmpty()) description = modeDescription(id);
        JSONObject out = new JSONObject();
        out.put("id", id);
        out.put("name", name.isEmpty() ? id : name);
        out.put("description", description);
        out.put("isDefault", item.optBoolean("isDefault", false));
        Object broken = item.opt("broken");
        if (broken != null && broken != JSONObject.NULL && !Boolean.FALSE.equals(broken)
                && !"false".equals(broken) && !broken.toString().isEmpty()) out.put("broken", broken.toString());
        return out;
    }

    static JSONObject normalizePermissionOption(JSONObject item) throws Exception {
        String id = ApiText(item, "value");
        String name = ApiText(item, "name");
        String description = ApiText(item, "description");
        String builtinName = permissionName(id);
        if (!builtinName.isEmpty()) {
            name = builtinName;
            description = permissionDescription(id);
        }
        if (name.trim().isEmpty()) name = id;
        JSONObject out = new JSONObject();
        out.put("id", id);
        out.put("name", name);
        out.put("description", description);
        return out;
    }

    static String modeName(String id) {
        if ("standard".equals(id) || "default".equals(id)) return "标准模式";
        if ("chat".equals(id)) return "聊天模式";
        if ("ptc".equals(id)) return "PTC 模式";
        if ("minimal".equals(id)) return "极简模式";
        if ("cordis".equals(id)) return "创造模式";
        return id == null ? "" : id;
    }

    static String modeDescription(String id) {
        if ("standard".equals(id) || "default".equals(id)) {
            return "处理代码、文件和资料，按需使用检索、编辑和终端等工具。";
        }
        if ("chat".equals(id)) return "日常对话与搜索，不读写文件，也不运行命令。";
        if ("ptc".equals(id)) return "适合批量调用工具，并整理、统计或汇总结果。";
        if ("minimal".equals(id)) return "使用终端和图片读取工具，支持上下文压缩。";
        if ("cordis".equals(id)) return "通过对话定制 DSH，添加插件、工具或新界面。";
        return "";
    }

    static String permissionName(String id) {
        if ("read-only".equals(id)) return "仅可查看";
        if ("workspace-write".equals(id)) return "工作区内修改";
        if ("danger-full-access".equals(id)) return "完全权限";
        if ("auto".equals(id)) return "自动审查";
        return "";
    }

    static String permissionDescription(String id) {
        if ("read-only".equals(id)) return "只能查看内容，不能修改文件或运行命令。";
        if ("workspace-write".equals(id)) return "可在工作区内修改文件，超出范围时需要确认。";
        if ("danger-full-access".equals(id)) return "可直接修改文件、运行命令，减少确认步骤。";
        if ("auto".equals(id)) return "无沙箱运行，每次工具调用前由模型自动审查。";
        return "";
    }

    private static void requireOk(JSONObject result, String fallback) throws RemoteConnection.RemoteException {
        if (result != null && result.optBoolean("ok", true)) return;
        JSONObject error = result == null ? null : result.optJSONObject("error");
        String code = error == null ? "REMOTE_ERROR" : error.optString("code", "REMOTE_ERROR");
        String message = error == null ? fallback : error.optString("message", fallback);
        if (message == null || message.isEmpty()) message = fallback;
        throw new RemoteConnection.RemoteException(code, message);
    }

    private JSONObject answerResponse(JSONObject body) throws Exception {
        String sessionId = body.optString("sessionId", "");
        String callId = body.optString("callId", "");
        String eventId = body.optString("eventId", "");
        JSONArray answers = body.optJSONArray("answers");
        if (answers == null) answers = new JSONArray();
        if (sessionId.isEmpty() || answers.length() == 0) {
            throw new RemoteConnection.RemoteException("BAD_REQUEST", "缺少 sessionId 或 answers");
        }
        JSONArray normalized = new JSONArray();
        for (int i = 0; i < answers.length(); i++) {
            JSONObject item = answers.optJSONObject(i);
            if (item == null) continue;
            JSONObject answer = new JSONObject();
            answer.put("id", item.optString("id", ""));
            JSONArray selected = new JSONArray();
            JSONArray rawSelected = item.optJSONArray("selected");
            if (rawSelected != null) {
                for (int j = 0; j < rawSelected.length(); j++) selected.put(String.valueOf(rawSelected.opt(j)));
            }
            answer.put("selected", selected);
            String custom = item.optString("custom", "");
            if (!custom.isEmpty()) answer.put("custom", custom);
            normalized.put(answer);
        }
        if (eventId.isEmpty()) eventId = eventIdForCall(callId);
        String clientId;
        synchronized (eventLock) { clientId = eventClientId; }
        if (!eventId.isEmpty() && !clientId.isEmpty()) {
            try {
                JSONObject args = new JSONObject();
                args.put("clientId", clientId);
                args.put("eventId", eventId);
                JSONObject outcome = new JSONObject();
                outcome.put("kind", "result");
                JSONObject value = new JSONObject();
                value.put("answers", normalized);
                outcome.put("value", value);
                args.put("outcome", outcome);
                JSONObject result = harnessCall("$events/result", args, 30_000L);
                if (result.optBoolean("ok", true)) {
                    removeEventQuestion(callId, eventId);
                    sessionCache = null;
                    invalidateSessionPages();
                    JSONObject out = new JSONObject();
                    out.put("ok", true);
                    out.put("via", "events");
                    return out;
                }
            } catch (Exception ignored) {
                // 事件流可能已更换 clientId，退回 RPC 通道。
            }
        }
        if (callId.isEmpty()) {
            throw new RemoteConnection.RemoteException("BAD_REQUEST", "这个提问已失效，请让电脑端重新提问");
        }
        JSONObject args = new JSONObject();
        args.put("agentId", sessionId);
        args.put("callId", callId);
        JSONObject answer = new JSONObject();
        answer.put("answers", normalized);
        args.put("answer", answer);
        JSONObject result = harnessCall("userQuestions/answer", args, 30_000L);
        removeEventQuestion(callId, eventId);
        sessionCache = null;
        invalidateSessionPages();
        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("via", "rpc");
        out.put("accepted", result.optBoolean("ok", true) && result.optBoolean("value", true));
        return out;
    }

    private JSONObject approvalsResponse() throws Exception {
        JSONObject out = new JSONObject();
        out.put("ok", true);
        JSONArray list = new JSONArray();
        long now = System.currentTimeMillis();
        synchronized (eventLock) {
            pruneEventsLocked(now);
            for (JSONObject record : eventApprovals.values()) {
                JSONObject item = new JSONObject(record.toString());
                item.put("ageMs", Math.max(0L, now - record.optLong("at", now)));
                list.put(item);
            }
        }
        out.put("approvals", list);
        return out;
    }

    private JSONObject approvalDecisionResponse(JSONObject body) throws Exception {
        String eventId = body.optString("eventId", "");
        String decision = "allowed-once".equals(body.optString("decision", "")) ? "allowed-once" : "rejected";
        JSONObject record;
        String clientId;
        synchronized (eventLock) {
            record = eventApprovals.get(eventId);
            clientId = eventClientId;
            if (record == null || clientId.isEmpty()) {
                throw new RemoteConnection.RemoteException("CONFLICT", "这个审批已失效，请在电脑端处理");
            }
        }
        JSONObject args = new JSONObject();
        args.put("clientId", clientId);
        args.put("eventId", eventId);
        JSONObject outcome = new JSONObject();
        outcome.put("kind", "result");
        outcome.put("value", decision);
        args.put("outcome", outcome);
        JSONObject result = harnessCall("$events/result", args, 30_000L);
        if (!result.optBoolean("ok", true)) {
            throw new RemoteConnection.RemoteException("CONFLICT", "审批未能送达电脑：" + result.optString("error", ""));
        }
        synchronized (eventLock) { eventApprovals.remove(eventId); }
        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("decision", decision);
        return out;
    }

    private JSONObject renameResponse(JSONObject body) throws Exception {
        String sessionId = body.optString("id", "");
        String title = body.optString("title", "").trim();
        if (sessionId.isEmpty() || title.isEmpty()) {
            throw new RemoteConnection.RemoteException("BAD_REQUEST", "缺少 id 或 title");
        }
        JSONObject args = new JSONObject();
        JSONObject request = new JSONObject();
        request.put("sessionId", sessionId);
        request.put("title", title);
        args.put("request", request);
        JSONObject result = harnessCall("session/rename", args, 30_000L);
        sessionCache = null;
        invalidateSessionPages();
        JSONObject value = result.optJSONObject("value");
        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("title", value == null ? title : value.optString("title", title));
        return out;
    }

    private JSONObject queueResponse(JSONObject body) throws Exception {
        String sessionId = body.optString("id", "");
        String itemId = body.optString("itemId", "");
        if (sessionId.isEmpty()) throw new RemoteConnection.RemoteException("BAD_REQUEST", "缺少 id");
        if (itemId.isEmpty()) throw new RemoteConnection.RemoteException("BAD_REQUEST", "缺少 itemId");
        String kind = body.optString("kind", "remove");
        JSONObject action = new JSONObject();
        if ("remove".equals(kind)) {
            action.put("kind", "remove");
        } else if ("steer".equals(kind)) {
            action.put("kind", "steer");
        } else if ("edit".equals(kind)) {
            action.put("kind", "edit");
            JSONArray content = new JSONArray();
            JSONObject block = new JSONObject();
            block.put("type", "text");
            block.put("text", body.optString("text", ""));
            content.put(block);
            action.put("content", content);
        } else {
            throw new RemoteConnection.RemoteException("BAD_REQUEST", "未知的队列操作：" + kind);
        }
        JSONObject args = new JSONObject();
        JSONObject request = new JSONObject();
        request.put("sessionId", sessionId);
        request.put("itemId", itemId);
        request.put("action", action);
        args.put("request", request);
        JSONObject result = harnessCall("session/updateQueue", args, 30_000L);
        sessionCache = null;
        invalidateSessionPages();
        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("value", result.opt("value"));
        return out;
    }

    private JSONObject selectModelResponse(JSONObject body) throws Exception {
        String sessionId = body.optString("sessionId", "");
        String provider = body.optString("provider", "");
        String model = body.optString("model", "");
        if (sessionId.isEmpty() || provider.isEmpty() || model.isEmpty()) {
            throw new RemoteConnection.RemoteException("BAD_REQUEST", "缺少 sessionId、provider 或 model");
        }
        JSONObject args = new JSONObject();
        JSONObject request = new JSONObject();
        request.put("sessionId", sessionId);
        request.put("provider", provider);
        request.put("model", model);
        String effort = body.optString("effort", "");
        if (!effort.isEmpty()) request.put("reasoningEffort", effort);
        args.put("request", request);
        JSONObject result = harnessCall("session/selectModel", args, 30_000L);
        JSONObject selected = result.optJSONObject("value");
        if (selected != null) selected = selected.optJSONObject("selected");
        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("provider", selected == null ? provider : selected.optString("provider", provider));
        out.put("model", selected == null ? model : selected.optString("model", model));
        out.put("effort", selected == null ? "" : selected.optString("reasoningEffort", ""));
        return out;
    }

    /**
     * 文件浏览走 workspaceFiles/* 系列 RPC。
     * 安全边界在 Host 侧：它按会话工作目录限定，客户端不需要再做白名单。
     */
    private JSONObject filesResponse(Map<String, String> params) throws Exception {
        String sessionId = value(params, "id");
        String relative = value(params, "path");
        if (sessionId.isEmpty()) throw new RemoteConnection.RemoteException("BAD_REQUEST", "缺少 id 参数");
        if (relative.isEmpty()) relative = ".";
        JSONObject args = new JSONObject();
        // DSH 原生 workspaceFiles/* 的作用域字段名是 workspaceFileScopeId；
        // 插件按 sessionId 找不到工作目录时不会报缺字段，而是直接判成越界。
        args.put("workspaceFileScopeId", sessionId);
        args.put("path", relative);
        JSONObject result = harnessCall("workspaceFiles/list", args, 30_000L);
        if (!result.optBoolean("ok", true)) {
            JSONObject error = result.optJSONObject("error");
            throw new RemoteConnection.RemoteException(error == null ? "WORKSPACE_LIST_FAILED" : error.optString("code", "WORKSPACE_LIST_FAILED"),
                    error == null ? "读取目录失败" : error.optString("message", "读取目录失败"));
        }
        JSONObject value = result.optJSONObject("value");
        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("root", value == null ? "" : value.optString("root", ""));
        out.put("path", relative);
        out.put("parent", relative.isEmpty() || ".".equals(relative) ? "" : parentOf(relative));
        JSONArray entries = new JSONArray();
        JSONArray raw = value == null ? null : value.optJSONArray("entries");
        if (raw != null) {
            for (int i = 0; i < raw.length(); i++) {
                JSONObject source = raw.optJSONObject(i);
                if (source == null) continue;
                JSONObject entry = new JSONObject();
                try {
                    entry.put("name", ApiText(source, "name"));
                    String type = ApiText(source, "type");
                    if (type.isEmpty()) type = source.optBoolean("isDirectory", false) ? "directory"
                            : (source.optBoolean("isFile", false) ? "file" : "other");
                    entry.put("type", type);
                    entry.put("size", source.optLong("size", 0L));
                    entry.put("mtime", source.optLong("mtime", source.optLong("modifiedAt", 0L)));
                    entry.put("language", ApiText(source, "language"));
                } catch (Exception ignored) { }
                entries.put(entry);
            }
        }
        out.put("entries", entries);
        out.put("truncated", value != null && value.optBoolean("truncated", false));
        return out;
    }

    private JSONObject fileResponse(Map<String, String> params) throws Exception {
        String sessionId = value(params, "id");
        if (sessionId.isEmpty()) sessionId = value(params, "session");
        String relative = value(params, "path");
        if (sessionId.isEmpty() || relative.isEmpty()) {
            throw new RemoteConnection.RemoteException("BAD_REQUEST", "缺少 id 或 path 参数");
        }
        JSONObject args = new JSONObject();
        args.put("workspaceFileScopeId", sessionId);
        args.put("path", relative);
        JSONObject range = new JSONObject();
        // 原生范围是 1 起始的字节偏移。
        range.put("offset", 1);
        range.put("length", 256 * 1024);
        args.put("range", range);
        JSONObject result = harnessCall("workspaceFiles/read", args, 60_000L);
        if (!result.optBoolean("ok", true)) {
            JSONObject error = result.optJSONObject("error");
            throw new RemoteConnection.RemoteException(error == null ? "WORKSPACE_READ_FAILED" : error.optString("code", "WORKSPACE_READ_FAILED"),
                    error == null ? "读取文件失败" : error.optString("message", "读取文件失败"));
        }
        JSONObject value = result.optJSONObject("value");
        JSONObject out = new JSONObject();
        out.put("ok", true);
        if (value != null) {
            for (String key : new String[] {"name", "path", "kind", "language", "size",
                    "mtime", "truncated", "text", "base64"}) {
                if (value.has(key)) out.put(key, value.opt(key));
            }
        }
        return out;
    }

    private JSONObject terminalsResponse(Map<String, String> params) throws Exception {
        String sessionId = value(params, "id");
        if (sessionId.isEmpty()) throw new RemoteConnection.RemoteException("BAD_REQUEST", "缺少 id 参数");
        JSONObject args = new JSONObject();
        args.put("sessionId", sessionId);
        JSONObject result = harnessCall("terminal/list", args, 30_000L);
        JSONArray raw = result.optJSONArray("value");
        JSONArray list = new JSONArray();
        if (raw != null) {
            for (int i = 0; i < raw.length(); i++) {
                JSONObject item = raw.optJSONObject(i);
                if (item == null) continue;
                String id = item.optString("id", "");
                JSONObject entry = new JSONObject();
                entry.put("id", id);
                entry.put("title", ApiText(item, "title"));
                entry.put("cwd", ApiText(item, "cwd"));
                entry.put("state", ApiText(item, "state"));
                entry.put("cols", item.optInt("cols", 0));
                entry.put("rows", item.optInt("rows", 0));
                JSONObject shell = item.optJSONObject("shell");
                entry.put("shell", shell == null ? "" : ApiText(shell, "name"));
                boolean attached = false;
                synchronized (terminals) { attached = id.length() > 0 && terminals.containsKey(id); }
                entry.put("attached", attached);
                list.put(entry);
            }
        }
        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("terminals", list);
        return out;
    }

    private static final class TerminalRecord {
        StringBuilder documentOutput;
        String id = "";
        String sessionId = "";
        String streamId = "";
        String attachmentId = "";
        JSONArray frames = new JSONArray();
        int nextSeq = 1;
        int firstSeq = 1;
        int chars = 0;
        boolean truncated = false;
        boolean writable = false;
        volatile boolean ended = false;
        JSONObject info;
        int cols = 0;
        int rows = 0;
    }

    private JSONObject terminalAction(JSONObject body) throws Exception {
        String action = body.optString("action", "");
        if ("create".equals(action)) {
            String sessionId = body.optString("id", "");
            if (sessionId.isEmpty()) throw new RemoteConnection.RemoteException("BAD_REQUEST", "缺少 id（会话）参数");
            int cols = Math.max(20, Math.min(400, body.optInt("cols", 80)));
            int rows = Math.max(6, Math.min(200, body.optInt("rows", 24)));
            String id = "t-" + randomHex(8);
            JSONObject request = new JSONObject();
            request.put("id", id);
            request.put("cols", cols);
            request.put("rows", rows);
            String shellPath = body.optString("shellPath", "");
            if (!shellPath.isEmpty()) request.put("shellPath", shellPath);
            JSONObject args = new JSONObject();
            args.put("agentId", sessionId);
            args.put("request", request);
            JSONObject result = harnessCall("terminal/create", args, 30_000L);
            TerminalRecord record = new TerminalRecord();
            record.id = id;
            record.sessionId = sessionId;
            record.info = result.optJSONObject("value");
            if (record.info == null) record.info = new JSONObject();
            record.cols = record.info.optInt("cols", cols);
            record.rows = record.info.optInt("rows", rows);
            synchronized (terminals) { terminals.put(id, record); }
            openTerminalStream(record);
            JSONObject out = new JSONObject();
            out.put("ok", true);
            out.put("terminal", terminalDescribe(record));
            return out;
        }
        if ("attach".equals(action)) {
            String sessionId = body.optString("id", "");
            String terminalId = body.optString("terminalId", "");
            if (sessionId.isEmpty() || terminalId.isEmpty()) {
                throw new RemoteConnection.RemoteException("BAD_REQUEST", "缺少 id 或 terminalId");
            }
            TerminalRecord record;
            synchronized (terminals) { record = terminals.get(terminalId); }
            if (record == null) {
                record = new TerminalRecord();
                record.id = terminalId;
                record.sessionId = sessionId;
                synchronized (terminals) { terminals.put(terminalId, record); }
            }
            openTerminalStream(record);
            JSONObject out = new JSONObject();
            out.put("ok", true);
            out.put("terminal", terminalDescribe(record));
            return out;
        }
        String terminalId = body.optString("terminalId", "");
        TerminalRecord record;
        synchronized (terminals) { record = terminals.get(terminalId); }
        if ("input".equals(action)) {
            if (record == null) throw new RemoteConnection.RemoteException("BAD_REQUEST", "终端不存在或尚未附加");
            if (record.streamId.isEmpty()) throw new RemoteConnection.RemoteException("BAD_REQUEST", "终端未连接");
            JSONObject args = new JSONObject();
            args.put("agentId", record.sessionId);
            args.put("id", record.id);
            args.put("attachmentId", record.attachmentId);
            args.put("data", body.optString("data", ""));
            harnessCall("terminal/write", args, 30_000L);
            JSONObject out = new JSONObject();
            out.put("ok", true);
            return out;
        }
        if ("resize".equals(action)) {
            if (record == null) throw new RemoteConnection.RemoteException("BAD_REQUEST", "终端不存在或尚未附加");
            if (record.streamId.isEmpty()) throw new RemoteConnection.RemoteException("BAD_REQUEST", "终端未连接");
            JSONObject args = new JSONObject();
            args.put("agentId", record.sessionId);
            args.put("id", record.id);
            args.put("attachmentId", record.attachmentId);
            args.put("cols", Math.max(20, Math.min(400, body.optInt("cols", 80))));
            args.put("rows", Math.max(6, Math.min(200, body.optInt("rows", 24))));
            harnessCall("terminal/resize", args, 30_000L);
            JSONObject out = new JSONObject();
            out.put("ok", true);
            return out;
        }
        if ("close".equals(action)) {
            if (record != null) closeTerminal(record);
            JSONObject out = new JSONObject();
            out.put("ok", true);
            return out;
        }
        throw new RemoteConnection.RemoteException("BAD_REQUEST", "未知的 action");
    }

    private void openTerminalStream(TerminalRecord record) throws Exception {
        if (!record.streamId.isEmpty()) return;
        ensureConnected();
        if (record.attachmentId.isEmpty()) record.attachmentId = java.util.UUID.randomUUID().toString();
        String streamId = "term:" + record.id;
        record.streamId = streamId;
        JSONObject args = new JSONObject();
        args.put("agentId", record.sessionId);
        args.put("id", record.id);
        args.put("attachmentId", record.attachmentId);
        JSONObject payload = new JSONObject();
        payload.put("args", args);
        JSONObject params = new JSONObject();
        params.put("streamId", streamId);
        params.put("endpoint", "terminal/follow");
        params.put("payload", payload);
        try {
            connection.call("harness.remote.stream.open", params, 15_000L);
            record.ended = false;
        } catch (Exception error) {
            record.streamId = "";
            record.ended = true;
            throw error;
        }
    }

    private void closeTerminal(TerminalRecord record) throws Exception {
        String streamId;
        synchronized (record) { streamId = record.streamId; record.streamId = ""; record.ended = true; }
        if (!streamId.isEmpty() && connection != null && connection.isReady()) {
            try {
                JSONObject params = new JSONObject();
                params.put("streamId", streamId);
                connection.call("harness.remote.stream.close", params, 5_000L);
            } catch (Exception ignored) { }
        }
        synchronized (terminals) { terminals.remove(record.id); }
        try {
            JSONObject args = new JSONObject();
            args.put("agentId", record.sessionId);
            args.put("id", record.id);
            harnessCall("terminal/close", args, 15_000L);
        } catch (Exception ignored) { }
    }

    private JSONObject terminalDescribe(TerminalRecord record) throws Exception {
        synchronized (record) {
            JSONObject out = new JSONObject();
            out.put("ok", true);
            out.put("id", record.id);
            out.put("title", record.info == null ? "" : ApiText(record.info, "title"));
            out.put("cwd", record.info == null ? "" : ApiText(record.info, "cwd"));
            out.put("state", record.info == null ? "" : ApiText(record.info, "state"));
            out.put("cols", record.cols);
            out.put("rows", record.rows);
            out.put("writable", record.writable);
            out.put("nextSeq", record.nextSeq - 1);
            return out;
        }
    }

    private JSONObject terminalOutput(Map<String, String> params) throws Exception {
        String id = value(params, "id");
        if (id.isEmpty()) throw new RemoteConnection.RemoteException("BAD_REQUEST", "缺少 id 参数");
        int since = 0;
        try { since = Integer.parseInt(value(params, "since")); } catch (Exception ignored) { }
        TerminalRecord record;
        synchronized (terminals) { record = terminals.get(id); }
        if (record == null) throw new RemoteConnection.RemoteException("NOT_FOUND", "终端不存在或尚未附加");
        JSONObject out = new JSONObject();
        synchronized (record) {
            JSONArray frames = new JSONArray();
            int next = since;
            for (int i = 0; i < record.frames.length(); i++) {
                JSONObject frame = record.frames.optJSONObject(i);
                if (frame == null || frame.optInt("seq", 0) <= since) continue;
                frames.put(frame);
                next = frame.optInt("seq", next);
                if (frames.length() >= 240) break;
            }
            out.put("ok", true);
            out.put("id", id);
            out.put("frames", frames);
            out.put("next", next);
            out.put("nextSeq", next);
            out.put("truncated", record.truncated && since < record.firstSeq);
            out.put("writable", record.writable);
            out.put("ended", record.ended);
            out.put("cols", record.cols);
            out.put("rows", record.rows);
            out.put("state", record.info == null ? "" : ApiText(record.info, "state"));
            out.put("title", record.info == null ? "" : ApiText(record.info, "title"));
            out.put("cwd", record.info == null ? "" : ApiText(record.info, "cwd"));
        }
        return out;
    }

    private void pushTerminalFrame(TerminalRecord record, String kind, String text) {
        if (record.documentOutput != null) {
            record.documentOutput.append(text);
            int tail = Math.max(0, record.documentOutput.length() - text.length() - 6);
            if (record.documentOutput.indexOf("~BYE!", tail) >= 0) record.ended = true;
            record.notifyAll();
            return;
        }
        JSONObject frame = new JSONObject();
        try {
            frame.put("seq", record.nextSeq);
            frame.put("kind", kind);
            frame.put("data", text == null ? "" : text);
        } catch (Exception ignored) { }
        record.nextSeq++;
        record.frames.put(frame);
        record.chars += text == null ? 0 : text.length();
        while (record.frames.length() > 1500 || record.chars > 400000) {
            JSONObject dropped = record.frames.optJSONObject(0);
            if (dropped == null) { record.frames = new JSONArray(); break; }
            record.chars -= ApiText(dropped, "data").length();
            record.firstSeq = dropped.optInt("seq", record.firstSeq) + 1;
            record.frames = sliceFrom(record.frames, 1);
            record.truncated = true;
        }
    }

    private static JSONArray sliceFrom(JSONArray source, int start) {
        JSONArray out = new JSONArray();
        for (int i = start; i < source.length(); i++) out.put(source.opt(i));
        return out;
    }

    private void handleTerminalFrame(String streamId, JSONObject value) {
        if (streamId == null || streamId.isEmpty() || value == null) return;
        TerminalRecord record;
        synchronized (terminals) {
            record = null;
            for (TerminalRecord item : terminals.values()) {
                if (streamId.equals(item.streamId)) { record = item; break; }
            }
        }
        if (record == null) return;
        String type = value.optString("type", "");
        synchronized (record) {
            if ("snapshot".equals(type)) {
                record.frames = new JSONArray();
                record.chars = 0;
                record.truncated = false;
                record.firstSeq = record.nextSeq;
                record.writable = value.optBoolean("writable", false);
                JSONObject info = value.optJSONObject("info");
                if (info != null) record.info = info;
                if (record.info != null) {
                    record.cols = record.info.optInt("cols", record.cols);
                    record.rows = record.info.optInt("rows", record.rows);
                }
                String screen = ApiText(value, "screen");
                if (!screen.isEmpty()) pushTerminalFrame(record, "reset", screen);
            } else if ("output".equals(type)) {
                pushTerminalFrame(record, "output", ApiText(value, "data"));
            } else if ("state".equals(type)) {
                record.writable = value.optBoolean("writable", record.writable);
                JSONObject info = value.optJSONObject("info");
                if (info != null) record.info = info;
                pushTerminalFrame(record, "state", "");
            }
        }
    }

    private final Object documentLock = new Object();
    private TerminalRecord reader;

    private JSONObject documents(JSONObject body) throws Exception {
        synchronized (documentLock) {
            if ("close".equals(body.optString("action"))) {
                stopReader();
                return new JSONObject();
            }
            try {
                synchronized (terminals) {
                    if (reader != null && !terminals.containsKey(reader.id)) reader = null;
                }
                if (reader != null && reader.ended) stopReader();
                if (reader == null) startReader(body.optString("id"));
                if ("read".equals(body.optString("action"))) {
                    String path = body.optString("path");
                    if (!path.matches("^[A-Za-z]:[\\\\/].*")) {
                        JSONObject session = findSession(body.optString("id"));
                        String cwd = session == null ? "" : session.optString("cwd");
                        if (cwd.isEmpty()) throw new Exception("找不到此会话的工作目录");
                        body.put("path", cwd + "\\" + path);
                    }
                }
                String request = Bytes.b64u(Bytes.utf8(body.toString()));
                writeReader(request);
                String output = waitForReader("~END!", 80000);
                java.util.regex.Matcher chunks = java.util.regex.Pattern.compile(
                        "~D([0-9]{5}):([A-Za-z0-9_-]+)!").matcher(output);
                StringBuilder payload = new StringBuilder();
                int expected = 0;
                while (chunks.find()) {
                    if (Integer.parseInt(chunks.group(1)) != expected++) throw new Exception("文档数据不完整，请重试");
                    payload.append(chunks.group(2));
                }
                if (expected == 0) throw new Exception("没有收到文档内容");
                JSONObject response = new JSONObject(Bytes.fromUtf8(Bytes.unb64u(payload.toString())));
                if ("read".equals(body.optString("action"))) response.put("path", body.optString("path"));
                return response;
            } catch (Exception failure) {
                stopReader();
                throw failure;
            }
        }
    }

    private void startReader(String session) throws Exception {
        if (session.isEmpty()) {
            for (JSONObject item : sessionIndex()) {
                if (!item.optBoolean("subagent")) { session = item.optString("id"); break; }
            }
        }
        if (session.isEmpty()) throw new Exception("请先在电脑上建立一个会话");
        JSONObject options = new JSONObject().put("action", "create").put("id", session)
                .put("cols", 240).put("rows", 20);
        String id = terminalAction(options).getJSONObject("terminal").getString("id");
        synchronized (terminals) { reader = terminals.get(id); }
        if (reader == null) throw new Exception("无法打开文档通道");
        synchronized (reader) {
            reader.documentOutput = new StringBuilder();
            long deadline = System.nanoTime() + 8000000000L;
            while (!reader.writable && !reader.ended && System.nanoTime() < deadline) reader.wait(100);
            if (!reader.writable) throw new Exception("电脑终端未就绪");
        }
        String script = "$run=(Get-ItemProperty 'HKCU:\\Software\\Microsoft\\Windows\\CurrentVersion\\Run').DshRelay;"
                + "$dir=Split-Path -LiteralPath ($run.Split([char]34)[1]);"
                + "& (Join-Path $dir 'documents/start.ps1')";
        String encoded = Bytes.b64u(script.getBytes("UTF-16LE")).replace('-', '+').replace('_', '/');
        while (encoded.length() % 4 != 0) encoded += "=";
        writeReader("pwsh.exe -NoProfile -NonInteractive -EncodedCommand " + encoded);
        waitForReader("~READY!", 15000);
    }

    private void writeReader(String line) throws Exception {
        terminalAction(new JSONObject().put("action", "input").put("terminalId", reader.id).put("data", line + "\r"));
    }

    private String waitForReader(String marker, int timeout) throws Exception {
        long deadline = System.nanoTime() + timeout * 1000000L;
        synchronized (reader) {
            StringBuilder buf = reader.documentOutput;
            int offset = 0;
            while (buf.indexOf(marker, offset) < 0) {
                if (reader.ended || !isAvailable() || buf.length() > 600000 || System.nanoTime() > deadline)
                    throw new Exception("文档通道未响应，请检查电脑上的交接助手和阅读组件");
                offset = Math.max(0, buf.length() - marker.length());
                reader.wait(300);
            }
            String result = buf.toString();
            buf.setLength(0);
            return result.replaceAll("\\x1b\\[[0-9;?]*[ -/]*[@-~]", "").replace("\r", "").replace("\n", "");
        }
    }

    private void stopReader() {
        if (reader == null) return;
        if (!reader.ended && reader.documentOutput != null) {
            try {
                writeReader("quit");
                waitForReader("~BYE!", 1500);
            } catch (Exception ignored) { }
        }
        try { closeTerminal(reader); } catch (Exception ignored) { }
        reader = null;
    }

    private static String randomHex(int bytes) {
        byte[] data = cn.dsh.remote.Bytes.random(bytes);
        StringBuilder out = new StringBuilder(bytes * 2);
        for (byte b : data) out.append(String.format("%02x", b & 0xff));
        return out.toString();
    }

    // ===== 事件流：提问 / 审批需要与电脑上同一条 clientId 回填 =====

    private void openEventStream() {
        RemoteConnection current = connection;
        if (current == null || !current.isReady()) return;
        String streamId = "ev-" + java.util.UUID.randomUUID().toString();
        try {
            JSONObject args = new JSONObject();
            JSONObject payload = new JSONObject();
            payload.put("args", args);
            JSONObject params = new JSONObject();
            params.put("streamId", streamId);
            params.put("endpoint", "$events");
            params.put("payload", payload);
            synchronized (eventLock) {
                if (current != connection || !eventStreamId.isEmpty()) return;
                eventStreamId = streamId;
                eventClientId = "";
            }
            current.call("harness.remote.stream.open", params, 15_000L);
        } catch (Exception error) {
            synchronized (eventLock) {
                if (!streamId.equals(eventStreamId)) return;
                eventStreamId = "";
                eventClientId = "";
            }
            if (current == connection && current.isReady()) scheduleEventReconnect(streamId);
        }
    }

    private void routeFrame(String streamId, JSONObject value) {
        if (feed.frame(streamId, value)) return;
        String events;
        synchronized (eventLock) { events = eventStreamId; }
        if (streamId.equals(events)) handleEventFrame(value);
        else if (!handleWorkspaceFrame(streamId, value)) handleTerminalFrame(streamId, value);
    }

    private void handleEvent(JSONObject message) {
        if (message == null) return;
        JSONObject payload = message.optJSONObject("payload");
        if (payload == null) return;
        String event = payload.optString("event", "");
        JSONObject data = payload.optJSONObject("data");
        if (data == null) return;
        if ("harness.remote.frame".equals(event)) {
            String streamId = data.optString("streamId", "");
            if (!data.optBoolean("hasValue", false)) return;
            JSONObject transfer = data.optJSONObject("transfer");
            if (transfer != null && "chunked".equals(transfer.optString("kind"))) {
                RemoteConnection source = connection;
                if (source == null) return;
                new Thread(() -> {
                    try {
                        source.receiveFrame(transfer, frame -> {
                            if (connection == source && streamId.equals(frame.optString("streamId")))
                                routeFrame(streamId, frame.optJSONObject("value"));
                        });
                    } catch (Exception error) {
                        feed.closed(streamId);
                    }
                }, "remote-frame").start();
                return;
            }
            JSONObject value = data.optJSONObject("value");
            routeFrame(streamId, value);
            return;
        }
        if ("harness.remote.stream.closed".equals(event)) {
            String streamId = data.optString("streamId", "");
            feed.closed(streamId);
            boolean isEvents = false;
            synchronized (eventLock) {
                isEvents = streamId.equals(eventStreamId);
                if (isEvents) { eventStreamId = ""; eventClientId = ""; }
            }
            if (isEvents) {
                scheduleEventReconnect(streamId);
                return;
            }
            synchronized (workspaceLock) {
                if (streamId.equals(workspaceStreamId)) {
                    workspaceStreamId = "";
                    workspaceBaseline = null;
                    workspaceLock.notifyAll();
                }
            }
            synchronized (terminals) {
                for (TerminalRecord record : terminals.values()) {
                    if (streamId.equals(record.streamId)) {
                        record.streamId = "";
                        record.ended = true;
                    }
                }
            }
        }
    }

    private boolean handleWorkspaceFrame(String streamId, JSONObject value) {
        boolean mine;
        synchronized (workspaceLock) {
            mine = streamId.equals(workspaceStreamId);
        }
        if (!mine) return false;
        if (value == null) return true;
        String type = value.optString("type", "");
        if ("baseline".equals(type) || "replace".equals(type)) {
            JSONObject baseline = value.optJSONObject("value");
            if (baseline != null) {
                synchronized (workspaceLock) {
                    if (streamId.equals(workspaceStreamId)) {
                        workspaceBaseline = baseline;
                        workspaceLock.notifyAll();
                    }
                }
            }
        }
        return true;
    }

    private void scheduleEventReconnect(final String closedStreamId) {
        new Thread(new Runnable() {
            @Override public void run() {
                try { Thread.sleep(1500L); } catch (InterruptedException ignored) { return; }
                RemoteConnection current = connection;
                if (current == null || !current.isReady()) return;
                synchronized (eventLock) {
                    if (!eventStreamId.isEmpty()) return;
                }
                openEventStream();
            }
        }, "remote-events-reconnect").start();
    }

    private void handleEventFrame(JSONObject frame) {
        if (frame == null) return;
        String type = frame.optString("type", "");
        if ("ready".equals(type)) {
            synchronized (eventLock) { eventClientId = frame.optString("clientId", ""); }
            return;
        }
        if ("emit".equals(type)) {
            JSONArray args = frame.optJSONArray("args");
            String event = frame.optString("event");
            if (args == null) return;
            if ("api-session/status".equals(event) && args.opt(1) instanceof Boolean) {
                sessionCache = null;
                feed.status(args.optString(0), args.optBoolean(1));
            } else if ("api-session/activity".equals(event)) {
                feed.status(args.optString(0), null);
            }
            return;
        }
        if ("waterfall".equals(type)) {
            String event = frame.optString("event", "");
            String eventId = frame.optString("eventId", "");
            if (eventId.isEmpty()) return;
            JSONObject request = frame.optJSONObject("request");
            if (request == null) request = new JSONObject();
            long now = System.currentTimeMillis();
            synchronized (eventLock) {
                pruneEventsLocked(now);
                if ("user-questions/request".equals(event)) {
                    String callId = request.optString("callId", "");
                    if (callId.isEmpty()) callId = eventId;
                    JSONObject record = new JSONObject();
                    try {
                        record.put("sessionId", frame.optString("agentId", ""));
                        record.put("callId", callId);
                        record.put("eventId", eventId);
                        record.put("state", "open");
                        record.put("questions", request.optJSONArray("questions"));
                        record.put("at", now);
                    } catch (Exception ignored) { }
                    eventQuestions.put(eventId, record);
                } else if ("approval/request".equals(event)) {
                    JSONObject record = new JSONObject();
                    try {
                        record.put("eventId", eventId);
                        record.put("sessionId", frame.optString("agentId", ""));
                        record.put("toolName", request.optString("toolName", ""));
                        record.put("callId", request.optString("callId", ""));
                        record.put("reason", request.optString("reason", ""));
                        record.put("displayReason", request.optString("displayReason", ""));
                        record.put("at", now);
                    } catch (Exception ignored) { }
                    eventApprovals.put(eventId, record);
                }
            }
            return;
        }
        if ("cancel".equals(type) || "canceled".equals(type)) {
            String eventId = frame.optString("eventId", "");
            if (!eventId.isEmpty()) {
                synchronized (eventLock) {
                    eventApprovals.remove(eventId);
                    eventQuestions.remove(eventId);
                }
            }
        }
    }

    private void pruneEventsLocked(long now) {
        List<String> removeQuestions = new ArrayList<String>();
        for (Map.Entry<String, JSONObject> entry : eventQuestions.entrySet()) {
            if (now - entry.getValue().optLong("at", now) > 600_000L) removeQuestions.add(entry.getKey());
        }
        for (String key : removeQuestions) eventQuestions.remove(key);
        List<String> removeApprovals = new ArrayList<String>();
        for (Map.Entry<String, JSONObject> entry : eventApprovals.entrySet()) {
            if (now - entry.getValue().optLong("at", now) > 600_000L) removeApprovals.add(entry.getKey());
        }
        for (String key : removeApprovals) eventApprovals.remove(key);
    }

    private void removeEventQuestion(String callId, String eventId) {
        synchronized (eventLock) {
            if (eventId != null && !eventId.isEmpty()) eventQuestions.remove(eventId);
            if (callId != null && !callId.isEmpty()) {
                List<String> remove = new ArrayList<String>();
                for (Map.Entry<String, JSONObject> entry : eventQuestions.entrySet()) {
                    if (callId.equals(entry.getValue().optString("callId", ""))) remove.add(entry.getKey());
                }
                for (String key : remove) eventQuestions.remove(key);
            }
        }
    }

    // ===== DSH RPC 封装 =====

    /** 调一个 DSH 端点，返回 {ok, value} 或 {ok:false, error}。 */
    private JSONObject harnessCall(String endpoint, JSONObject args, long timeoutMs) throws Exception {
        // 交给 RemoteConnection：它会在大响应时自动改用分块传输。
        RemoteConnection current = connection;
        if (current == null) throw new java.io.IOException("远程连接已断开");
        return current.harnessCall(endpoint, args, timeoutMs);
    }

    // ===== 会话列表整形（与中继 state.mjs 保持一致） =====

    private synchronized List<JSONObject> sessionIndex() throws Exception {
        long now = System.currentTimeMillis();
        List<JSONObject> cached = sessionCache;
        if (cached != null && now - sessionCacheAt < SESSION_CACHE_MS) return cached;

        JSONObject args = new JSONObject();
        args.put("_request", new JSONObject());
        JSONObject result = harnessCall("session/list", args, 60_000L);
        requireOk(result, "读取会话列表失败");
        JSONObject value = result.optJSONObject("value");
        List<JSONObject> list = new ArrayList<JSONObject>();
        JSONArray items = value == null ? null : value.optJSONArray("items");
        if (items != null) {
            for (int i = 0; i < items.length(); i++) {
                JSONObject item = items.optJSONObject(i);
                if (!visibleSession(item)) continue;
                list.add(normalizeSession(item));
            }
        }
        java.util.Collections.sort(list, new java.util.Comparator<JSONObject>() {
            @Override public int compare(JSONObject a, JSONObject b) {
                return Long.compare(b.optLong("updatedAt"), a.optLong("updatedAt"));
            }
        });
        sessionCacheAt = System.currentTimeMillis();
        knownSessions = list;
        sessionCache = list;
        return list;
    }

    private JSONObject findSession(String sessionId) throws Exception {
        for (JSONObject item : sessionIndex()) {
            if (sessionId.equals(item.optString("id", ""))) return item;
        }
        return null;
    }

    private static final java.util.regex.Pattern MEMORY_ID = java.util.regex.Pattern.compile(
            "mnemon-(?:review(?:-owner)?|task|run)-v[0-9]+-[0-9a-fA-F-]{36}");

    static boolean visibleSession(JSONObject row) {
        if (row == null || row.optString("sessionId").isEmpty() || row.optBoolean("archived")
                || row.optBoolean("hidden") || MEMORY_ID.matcher(row.optString("sessionId")).matches()
                || MEMORY_ID.matcher(row.optString("parentSessionId")).matches()) return false;
        JSONObject state = row.optJSONObject("projections");
        JSONObject values = state == null ? null : state.optJSONObject("values");
        JSONObject meta = values == null ? null : values.optJSONObject("sessionListMetadata");
        if (meta != null && (meta.optBoolean("hidden") || meta.optBoolean("archived"))) return false;
        boolean child = "subagent".equals(row.optString("origin"));
        if (child) return values == null || values.isNull("mnemonSubagentTokenUsage");
        return row.isNull("origin") && row.isNull("parentSessionId")
                && (!row.optBoolean("blank") || row.optBoolean("running") || row.optBoolean("agentAvailable"));
    }

    private JSONObject normalizeSession(JSONObject item) {
        JSONObject values = item.optJSONObject("projections");
        if (values != null) values = values.optJSONObject("values");
        if (values == null) values = new JSONObject();
        String origin = item.optString("origin", "");
        boolean isSubagent = "subagent".equals(origin);
        String cwd = item.optString("cwd", "");
        String title = values.optString("title", item.optString("title", ""));
        if (title.trim().isEmpty()) title = cwd.isEmpty() ? "未命名会话" : baseName(cwd);

        JSONObject model = null;
        JSONObject selection = values.optJSONObject("modelSelection");
        if (selection != null) {
            model = selection.optJSONObject("next");
            if (model == null) model = selection.optJSONObject("lastUsed");
        }
        JSONObject identity = values.optJSONObject("subagent");
        JSONObject timing = values.optJSONObject("subagentTiming");
        if (timing == null) timing = new JSONObject();
        JSONObject stats = values.optJSONObject("sessionStats");
        JSONObject inbox = values.optJSONObject("inbox");
        JSONObject activeQuestion = questionRecordOfSession(item);

        JSONObject out = new JSONObject();
        try {
            out.put("id", item.optString("sessionId", ""));
            out.put("title", title.trim());
            out.put("running", item.optBoolean("running", false));
            out.put("blank", item.optBoolean("blank", false));
            out.put("waiting", activeQuestion != null);
            if (activeQuestion != null) out.put("question", activeQuestion);
            out.put("updatedAt", item.optLong("updatedAt", 0L));
            JSONObject projections = item.optJSONObject("projections");
            out.put("seq", projections == null ? 0 : projections.optLong("asOfSeq", 0L));
            out.put("subagent", isSubagent);
            out.put("parentId", item.optString("parentSessionId", ""));
            out.put("subagentLabel", identity == null ? "" : identity.optString("label", ""));
            out.put("subagentMode", identity == null ? "" : identity.optString("mode", ""));
            out.put("agentAvailable", item.optBoolean("agentAvailable", false));
            out.put("settledMs", timing.optLong("settledMs", 0L));
            out.put("active", timing.has("active"));
            out.put("completed", timing.optBoolean("lastTurnCompleted", false));
            out.put("turns", stats == null ? 0 : stats.optInt("turns", 0));
            out.put("steps", stats == null ? 0 : stats.optInt("steps", 0));
            out.put("cwd", cwd);
            out.put("project", projectNameOf(cwd));
            out.put("projectPath", cwd);
            out.put("provider", model == null ? "" : model.optString("provider", ""));
            out.put("model", model == null ? "" : model.optString("model", ""));
            out.put("effort", model == null ? "" : model.optString("reasoningEffort", ""));
            // 排队消息在 projections.inbox 里：next-step 是插话，next-turn 是下一轮。
            out.put("queue", queueOf(inbox));
        } catch (Exception ignored) {
            // 字段都是基本类型，不会失败。
        }
        return out;
    }

    /** 从 projections.inbox 取出排队中的消息（next-step 与 next-turn 两段）。 */
    private static JSONArray queueOf(JSONObject inbox) {
        JSONArray out = new JSONArray();
        if (inbox == null) return out;
        for (String bucket : new String[] {"next-step", "next-turn"}) {
            JSONArray items = inbox.optJSONArray(bucket);
            if (items == null) continue;
            for (int i = 0; i < items.length(); i++) {
                JSONObject item = items.optJSONObject(i);
                if (item == null) continue;
                JSONObject entry = new JSONObject();
                try {
                    entry.put("id", item.optString("id", ""));
                    entry.put("text", textOfContent(item.optJSONArray("content")));
                    entry.put("bucket", bucket);
                } catch (Exception ignored) { }
                out.put(entry);
            }
        }
        return out;
    }

    private static String stateOf(JSONObject session) {
        if (session.optBoolean("running")) return "running";
        if (session.optBoolean("completed")) return "done";
        if (session.optBoolean("agentAvailable")) return "idle";
        return "done";
    }

    private static JSONObject questionOfSession(JSONObject item) {
        return questionRecordOfSession(item);
    }

    private static JSONObject questionRecordOfSession(JSONObject item) {
        JSONObject values = item.optJSONObject("projections");
        if (values != null) values = values.optJSONObject("values");
        if (values == null) return null;
        JSONObject questions = values.optJSONObject("userQuestions");
        if (questions == null) return null;
        JSONArray active = questions.optJSONArray("active");
        if (active != null && active.length() > 0) {
            JSONObject first = active.optJSONObject(0);
            if (first == null) return null;
            JSONArray list = first.optJSONArray("questions");
            if (list == null || list.length() == 0) return null;
            JSONObject record = new JSONObject();
            try {
                String callId = ApiText(first, "callId");
                record.put("callId", callId);
                record.put("sessionId", item.optString("sessionId", ""));
                record.put("eventId", "");
                record.put("state", ApiText(first, "state").isEmpty() ? "open" : ApiText(first, "state"));
                record.put("questions", list);
            } catch (Exception ignored) { }
            return record;
        }
        return null;
    }

    private static JSONArray normalizeQueue(JSONObject values) {
        JSONArray out = new JSONArray();
        if (values == null) return out;
        JSONObject inbox = values.optJSONObject("inbox");
        if (inbox != null) {
            for (String bucket : new String[] {"next-step", "next-turn"}) {
                JSONArray items = inbox.optJSONArray(bucket);
                if (items == null) continue;
                for (int i = 0; i < items.length(); i++) {
                    JSONObject item = items.optJSONObject(i);
                    if (item == null) continue;
                    String id = ApiText(item, "id");
                    if (id.isEmpty()) continue;
                    JSONObject entry = new JSONObject();
                    try {
                        entry.put("id", id);
                        entry.put("text", textOfContent(item.optJSONArray("content")));
                        entry.put("bucket", bucket);
                    } catch (Exception ignored) { }
                    out.put(entry);
                }
            }
        }
        return out;
    }

    private static JSONObject normalizePlan(JSONObject values) {
        JSONObject plan = new JSONObject();
        if (values == null) values = new JSONObject();
        try {
            JSONArray todos = new JSONArray();
            JSONArray rawTodos = values.optJSONArray("todos");
            if (rawTodos != null) {
                for (int i = 0; i < rawTodos.length(); i++) {
                    JSONObject item = rawTodos.optJSONObject(i);
                    if (item == null) continue;
                    String content = ApiText(item, "content");
                    if (content.isEmpty()) continue;
                    JSONObject todo = new JSONObject();
                    todo.put("content", content);
                    String status = ApiText(item, "status");
                    todo.put("status", status.isEmpty() ? "pending" : status);
                    todos.put(todo);
                }
            }
            plan.put("todos", todos);
            JSONObject mode = new JSONObject();
            JSONObject rawMode = values.optJSONObject("plan");
            mode.put("active", rawMode != null && rawMode.optBoolean("active", false));
            mode.put("pending", rawMode != null && rawMode.optBoolean("pending", false));
            plan.put("mode", mode);
            JSONObject team = new JSONObject();
            JSONArray members = new JSONArray();
            JSONArray tasks = new JSONArray();
            JSONObject rawTeam = values.optJSONObject("agentTeam");
            if (rawTeam != null) {
                JSONArray rawMembers = rawTeam.optJSONArray("members");
                if (rawMembers != null) {
                    for (int i = 0; i < rawMembers.length(); i++) {
                        JSONObject member = rawMembers.optJSONObject(i);
                        if (member == null) continue;
                        String name = ApiText(member, "name");
                        if (name.isEmpty()) continue;
                        JSONObject entry = new JSONObject();
                        entry.put("name", name);
                        String role = ApiText(member, "role");
                        entry.put("role", role.isEmpty() ? "teammate" : role);
                        String phase = ApiText(member, "phase");
                        entry.put("phase", phase.isEmpty() ? "active" : phase);
                        entry.put("error", ApiText(member, "error"));
                        members.put(entry);
                    }
                }
                JSONArray rawTasks = rawTeam.optJSONArray("tasks");
                if (rawTasks != null) {
                    for (int i = 0; i < rawTasks.length(); i++) {
                        JSONObject task = rawTasks.optJSONObject(i);
                        if (task == null) continue;
                        String status = ApiText(task, "status");
                        if ("deleted".equals(status)) continue;
                        String subject = ApiText(task, "subject");
                        if (subject.isEmpty()) continue;
                        JSONObject entry = new JSONObject();
                        entry.put("id", ApiText(task, "id"));
                        entry.put("subject", subject);
                        entry.put("status", status.isEmpty() ? "pending" : status);
                        entry.put("owner", ApiText(task, "ownerName"));
                        entry.put("ready", task.optBoolean("ready", false));
                        JSONArray blockedBy = new JSONArray();
                        JSONArray rawBlocked = task.optJSONArray("blockedBy");
                        if (rawBlocked != null) {
                            for (int j = 0; j < rawBlocked.length(); j++) blockedBy.put(String.valueOf(rawBlocked.opt(j)));
                        }
                        entry.put("blockedBy", blockedBy);
                        tasks.put(entry);
                    }
                }
            }
            team.put("members", members);
            team.put("tasks", tasks);
            plan.put("team", team);
            JSONObject rawGoal = values.optJSONObject("goal");
            JSONObject goal = rawGoal == null ? null : rawGoal.optJSONObject("goal");
            if (goal != null) {
                JSONObject entry = new JSONObject();
                entry.put("objective", ApiText(goal, "objective"));
                String phase = ApiText(goal, "phase");
                entry.put("phase", phase.isEmpty() ? "active" : phase);
                entry.put("rounds", rawGoal.optLong("roundsStarted", 0L));
                entry.put("maxRounds", goal.optLong("maxGoalRounds", 0L));
                entry.put("blockedReason", ApiText(goal, "blockedReason"));
                plan.put("goal", entry);
            }
            JSONObject identity = values.optJSONObject("subagent");
            if (identity != null) {
                JSONObject sub = new JSONObject();
                sub.put("label", ApiText(identity, "label"));
                sub.put("mode", ApiText(identity, "mode"));
                plan.put("subagent", sub);
            }
        } catch (Exception ignored) { }
        return plan;
    }

    private static JSONObject normalizeUsage(JSONObject values) {
        JSONObject usage = new JSONObject();
        if (values == null) values = new JSONObject();
        try {
            JSONObject tokens = values.optJSONObject("tokenUsage");
            if (tokens == null) tokens = new JSONObject();
            JSONObject pressure = values.optJSONObject("contextPressure");
            if (pressure == null) pressure = new JSONObject();
            JSONObject breakdown = values.optJSONObject("contextBreakdown");
            if (breakdown == null) breakdown = new JSONObject();
            JSONObject stats = values.optJSONObject("sessionStats");
            if (stats == null) stats = new JSONObject();
            long contextWindow = pressure.optLong("contextWindow", 0L);
            long pressureTokens = pressure.optLong("pressureTokens", 0L);
            usage.put("inputTokens", tokens.optLong("uncachedInputTokens", 0L));
            usage.put("outputTokens", tokens.optLong("outputTokens", 0L));
            usage.put("cacheReadTokens", tokens.optLong("cacheReadTokens", 0L));
            usage.put("cacheWriteTokens", tokens.optLong("cacheWriteTokens", 0L));
            usage.put("pressureTokens", pressureTokens);
            usage.put("projectedTokens", pressure.optLong("projectedTokens", 0L));
            usage.put("contextWindow", contextWindow);
            usage.put("percent", contextWindow > 0 ? Math.round((double) pressureTokens / contextWindow * 1000d) / 10d : 0d);
            usage.put("systemTokens", breakdown.optLong("systemTokens", 0L));
            usage.put("toolsTokens", breakdown.optLong("toolsTokens", 0L));
            usage.put("messageTokens", breakdown.optLong("messageTokens", 0L));
            usage.put("turns", stats.optLong("turns", 0L));
            usage.put("steps", stats.optLong("steps", 0L));
            usage.put("llmMs", stats.optLong("llmMs", 0L));
            usage.put("toolMs", stats.optLong("toolMs", 0L));
            usage.put("ttftMs", stats.optLong("ttftMs", 0L));
            JSONObject selection = values.optJSONObject("modelSelection");
            JSONObject model = selection == null ? null : selection.optJSONObject("next");
            usage.put("provider", model == null ? "" : ApiText(model, "provider"));
            usage.put("model", model == null ? "" : ApiText(model, "model"));
            usage.put("effort", model == null ? "" : ApiText(model, "reasoningEffort"));
            usage.put("agentPreset", ApiText(values, "agentPreset"));
        } catch (Exception ignored) { }
        return usage;
    }

    private static JSONArray groupByProject(JSONArray sessions) {
        Map<String, JSONObject> groups = new java.util.LinkedHashMap<String, JSONObject>();
        for (int i = 0; i < sessions.length(); i++) {
            JSONObject session = sessions.optJSONObject(i);
            if (session == null) continue;
            String name = session.optString("project", "");
            String key = name.isEmpty() ? "未分组" : name;
            JSONObject group = groups.get(key);
            if (group == null) {
                group = new JSONObject();
                try {
                    group.put("project", key);
                    group.put("path", session.optString("projectPath", ""));
                    group.put("sessions", new JSONArray());
                    group.put("running", 0);
                    group.put("waiting", 0);
                    group.put("updatedAt", 0L);
                } catch (Exception ignored) { }
                groups.put(key, group);
            }
            try {
                group.optJSONArray("sessions").put(session);
                if (session.optBoolean("running")) group.put("running", group.optInt("running") + 1);
                if (session.optBoolean("waiting")) group.put("waiting", group.optInt("waiting") + 1);
                if (session.optLong("updatedAt") > group.optLong("updatedAt")) {
                    group.put("updatedAt", session.optLong("updatedAt"));
                }
            } catch (Exception ignored) { }
        }
        List<JSONObject> list = new ArrayList<JSONObject>(groups.values());
        java.util.Collections.sort(list, new java.util.Comparator<JSONObject>() {
            @Override public int compare(JSONObject a, JSONObject b) {
                return Long.compare(b.optLong("updatedAt"), a.optLong("updatedAt"));
            }
        });
        return new JSONArray(list);
    }

    // ===== 步骤整形（与中继 normalizeSteps 一致） =====

    private static JSONArray normalizeSteps(JSONArray records) throws Exception {
        JSONArray steps = new JSONArray();
        Map<String, JSONObject> pendingTools = new HashMap<String, JSONObject>();
        Map<String, JSONObject> deliveries = new HashMap<>();
        JSONObject pendingAssistant = null;
        StringBuilder partialText = new StringBuilder(), partialThought = new StringBuilder();
        long partialSeq = 0, partialTime = 0;
        if (records == null) return steps;

        for (int i = 0; i < records.length(); i++) {
            JSONObject record = records.optJSONObject(i);
            if (record == null) continue;
            JSONObject event = record.optJSONObject("event");
            if (event == null) continue;
            long seq = event.optLong("seq", 0L);
            long time = event.optLong("time", 0L);
            JSONObject data = event.optJSONObject("data");
            if (data == null) data = new JSONObject();
            String type = event.optString("type", "");

            if ("assistant/chunk".equals(type) || type.startsWith("chunkrow/")) {
                JSONObject chunk = data.optJSONObject("chunk");
                String kind = chunk == null ? type : chunk.optString("type");
                boolean reasoning = "reasoning-delta".equals(kind) || "chunkrow/reasoning-chunks".equals(kind);
                if (reasoning || "text-delta".equals(kind) || "chunkrow/text-chunks".equals(kind)) {
                    StringBuilder target = reasoning ? partialThought : partialText;
                    if (chunk != null) target.append(chunk.optString("text"));
                    JSONArray texts = data.optJSONArray("texts");
                    if (texts != null) for (int j=0; j<texts.length(); j++) target.append(texts.optString(j));
                    if (partialSeq == 0) partialSeq = seq;
                    partialTime = time;
                }
                continue;
            }
            if ("turn/end".equals(type) || "turn/start".equals(type)) {
                if (partialText.length() > 0 || partialThought.length() > 0) {
                    if (pendingAssistant != null) pushAssistant(steps, pendingAssistant);
                    pendingAssistant = null;
                    steps.put(newAssistant(partialSeq, partialTime).put("text", partialText.toString())
                            .put("thinking", partialThought.toString()));
                }
                partialSeq = 0;
                partialText.setLength(0);
                partialThought.setLength(0);
            }
            if ("user/message".equals(type)) {
                JSONObject message = data.optJSONObject("message");
                if (message == null) message = data;
                if (!isHumanMessage(data)) continue;
                String text = textOfContent(message.optJSONArray("content"));
                JSONArray attached = new JSONArray();
                FileLinks.attachments(attached, message);
                if (text.isEmpty() && attached.length() == 0) continue;
                if (pendingAssistant != null) {
                    pushAssistant(steps, pendingAssistant);
                    pendingAssistant = null;
                }
                steps.put(step("message", seq, time, "user", text).put("files", attached));
                continue;
            }

            if ("assistant/message".equals(type)) {
                JSONObject message = data.optJSONObject("message");
                if (message == null) message = data;
                JSONArray content = message.optJSONArray("content");
                String text = textOfContent(content);
                String thinking = thinkingOfContent(content);
                if (thinking.isEmpty()) thinking = partialThought.toString();
                if (text.isEmpty()) text = partialText.toString();
                partialSeq = 0;
                partialText.setLength(0);
                partialThought.setLength(0);
                if (pendingAssistant == null) {
                    pendingAssistant = newAssistant(seq, time);
                }
                FileLinks.attachments(pendingAssistant.getJSONArray("files"), message);
                if (!text.isEmpty()) {
                    String existing = pendingAssistant.optString("text", "");
                    pendingAssistant.put("text", existing.isEmpty() ? text : existing + "\n\n" + text);
                }
                if (!thinking.isEmpty()) {
                    String existing = pendingAssistant.optString("thinking", "");
                    pendingAssistant.put("thinking", existing.isEmpty() ? thinking : existing + "\n\n" + thinking);
                }
                pendingAssistant.put("seq", seq);
                pendingAssistant.put("time", time);

                if (content != null) {
                    for (int c = 0; c < content.length(); c++) {
                        JSONObject block = content.optJSONObject(c);
                        if (block == null || !"tool-call".equals(block.optString("type", ""))) continue;
                        pushAssistant(steps, pendingAssistant);
                        pendingAssistant = newAssistant(seq, time);
                        String name = block.optString("name", "工具");
                        String label = toolLabel(name);
                        pendingAssistant.optJSONArray("tools").put(label);
                        String callId = block.optString("id", "");
                        if (!callId.isEmpty() && pendingTools.containsKey(callId)) continue;
                        JSONObject tool = toolStep(name, block.opt("arguments"), seq, time);
                        steps.put(tool);
                        if (isPresent(name)) addDelivery(steps, deliveries, callId, seq, time, block.opt("arguments"));
                        if (!callId.isEmpty()) pendingTools.put(callId, tool);
                    }
                }
                continue;
            }

            if ("tool/call".equals(type)) {
                String id = data.optString("callId", data.optString("id"));
                String name = data.optString("toolName", data.optString("name"));
                if (name.isEmpty() || pendingTools.containsKey(id)) continue;
                Object args = data.has("arguments") ? data.opt("arguments") : data.opt("input");
                if (pendingAssistant != null) {
                    pushAssistant(steps, pendingAssistant);
                    pendingAssistant = null;
                }
                JSONObject tool = toolStep(name, args, seq, time);
                steps.put(tool);
                if (!id.isEmpty()) pendingTools.put(id, tool);
                if (isPresent(name)) addDelivery(steps, deliveries, id, seq, time, args);
                continue;
            }
            if ("tool/result".equals(type)) {
                JSONObject message = data.optJSONObject("message");
                if (message == null) message = new JSONObject();
                JSONObject source = message.optJSONObject("source");
                String callId = message.optString("toolCallId", data.optString("callId",
                        source == null ? data.optString("toolCallId") : source.optString("callId")));
                if (pendingAssistant != null) {
                    pushAssistant(steps, pendingAssistant);
                    pendingAssistant = null;
                }
                JSONObject tool = callId.isEmpty() ? null : pendingTools.get(callId);
                String text = textOfContent(message.optJSONArray("content"));
                JSONArray files = filesOfMeta(data.optJSONObject("meta"));
                boolean isError = message.optBoolean("isError", data.optBoolean("isError", false));
                if (isError && deliveries.containsKey(callId)) deliveries.get(callId).remove("files");
                if (!isError) {
                    JSONArray delivered = new JSONArray();
                    FileLinks.attachments(delivered, message);
                    FileLinks.attachments(delivered, data);
                    JSONObject view = record.optJSONObject("view");
                    if (view != null) FileLinks.attachments(delivered, view);
                    JSONObject meta = data.optJSONObject("meta");
                    if (meta != null) FileLinks.attachments(delivered, meta);
                    if (delivered.length() > 0) addDelivery(steps, deliveries, callId, seq, time, delivered);
                }
                if (tool == null) {
                    JSONObject orphan = new JSONObject();
                    try {
                        orphan.put("kind", "tool");
                        orphan.put("seq", seq);
                        orphan.put("time", time);
                        orphan.put("name", "");
                        orphan.put("label", "工具结果");
                        orphan.put("detail", "");
                        orphan.put("status", isError ? "error" : "done");
                        orphan.put("result", clip(text, 1200));
                        orphan.put("files", files);
                        orphan.put("isError", isError);
                    } catch (Exception ignored) { }
                    steps.put(orphan);
                    continue;
                }
                try {
                    tool.put("status", isError ? "error" : "done");
                    tool.put("result", clip(text, 1200));
                    tool.put("isError", isError);
                    tool.put("files", files);
                    tool.put("resultSeq", seq);
                } catch (Exception ignored) { }
                continue;
            }

            if ("turn/end".equals(type)) {
                if (pendingAssistant != null) {
                    pushAssistant(steps, pendingAssistant);
                    pendingAssistant = null;
                }
            }
        }
        if (pendingAssistant != null) pushAssistant(steps, pendingAssistant);
        if (partialText.length() > 0 || partialThought.length() > 0) {
            JSONObject partial = newAssistant(partialSeq, partialTime);
            partial.put("text", partialText.toString()).put("thinking", partialThought.toString());
            steps.put(partial);
        }
        return steps;
    }

    private static JSONObject toolStep(String name, Object args, long seq, long time) throws Exception {
        return new JSONObject().put("kind", "tool").put("seq", seq).put("time", time)
                .put("name", name).put("label", toolLabel(name)).put("detail", describeToolCall(name, args))
                .put("status", "running").put("result", "").put("files", new JSONArray()).put("isError", false);
    }

    private static boolean isPresent(String name) {
        return "present_files".equalsIgnoreCase(name) || "present".equalsIgnoreCase(name);
    }

    private static void addDelivery(JSONArray steps, Map<String, JSONObject> deliveries, String id,
                                    long seq, long time, Object source) throws Exception {
        JSONObject previous = deliveries.get(id);
        if (previous != null) {
            FileLinks.collect(previous.getJSONArray("files"), source);
            return;
        }
        JSONArray files = new JSONArray();
        FileLinks.collect(files, source);
        if (files.length() == 0) return;
        JSONObject item = step("message", seq, time, "assistant", "").put("files", files);
        steps.put(item);
        if (!id.isEmpty()) deliveries.put(id, item);
    }

    private static JSONObject newAssistant(long seq, long time) {
        JSONObject step = new JSONObject();
        try {
            step.put("kind", "message");
            step.put("seq", seq);
            step.put("time", time);
            step.put("role", "assistant");
            step.put("text", "");
            step.put("thinking", "");
            step.put("files", new JSONArray());
            step.put("tools", new JSONArray());
        } catch (Exception ignored) { }
        return step;
    }

    private static void pushAssistant(JSONArray steps, JSONObject assistant) {
        String text = assistant.optString("text", "");
        String thinking = assistant.optString("thinking", "");
        int tools = assistant.optJSONArray("tools") == null ? 0 : assistant.optJSONArray("tools").length();
        if (text.isEmpty() && thinking.isEmpty() && tools == 0 && assistant.optJSONArray("files").length() == 0) return;
        steps.put(assistant);
    }

    private static JSONObject step(String kind, long seq, long time, String role, String text) {
        JSONObject step = new JSONObject();
        try {
            step.put("kind", kind);
            step.put("seq", seq);
            step.put("time", time);
            step.put("role", role);
            step.put("text", text);
            step.put("tools", new JSONArray());
        } catch (Exception ignored) { }
        return step;
    }

    /** 只保留真人消息：DSH 会注入大量系统 user/message。 */
    private static boolean isHumanMessage(JSONObject data) {
        JSONObject source = data.optJSONObject("source");
        if (source == null) return true;
        String kind = source.optString("kind", "");
        return "user".equals(kind) || "user-question-reply".equals(kind);
    }

    private static String textOfContent(JSONArray content) {
        if (content == null) return "";
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < content.length(); i++) {
            JSONObject block = content.optJSONObject(i);
            if (block == null) continue;
            if (!"text".equals(block.optString("type", ""))) continue;
            String text = block.optString("text", "");
            if (text.isEmpty()) continue;
            if (out.length() > 0) out.append('\n');
            out.append(text);
        }
        return out.toString();
    }

    private static String thinkingOfContent(JSONArray content) {
        if (content == null) return "";
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < content.length(); i++) {
            JSONObject block = content.optJSONObject(i);
            if (block == null) continue;
            String kind = block.optString("type");
            if (!"reasoning".equals(kind) && !"thinking".equals(kind)) continue;
            String text = block.optString("text", block.optString("thinking", ""));
            if (text.isEmpty()) continue;
            if (out.length() > 0) out.append('\n');
            out.append(text);
        }
        return out.toString();
    }

    private static JSONArray filesOfMeta(JSONObject meta) {
        JSONArray out = new JSONArray();
        if (meta == null) return out;
        JSONArray diffs = meta.optJSONArray("diffs");
        if (diffs == null) return out;
        for (int i = 0; i < diffs.length(); i++) {
            JSONObject diff = diffs.optJSONObject(i);
            if (diff == null) continue;
            String path = diff.optString("path", "");
            if (!path.isEmpty()) out.put(path);
        }
        return out;
    }

    private static JSONArray filesOf(JSONArray records) {
        // 会话里出现过的文件汇总：中继的 files 用于「查看文件」白名单。
        JSONArray out = new JSONArray();
        if (records == null) return out;
        java.util.Set<String> seen = new java.util.LinkedHashSet<String>();
        for (int i = 0; i < records.length(); i++) {
            JSONObject record = records.optJSONObject(i);
            if (record == null) continue;
            JSONObject event = record.optJSONObject("event");
            if (event == null) continue;
            JSONObject data = event.optJSONObject("data");
            if (data == null) continue;
            JSONArray diffs = filesOfMeta(data.optJSONObject("meta"));
            for (int j = 0; j < diffs.length(); j++) {
                String path = diffs.optString(j, "");
                if (path.isEmpty() || !seen.add(path)) continue;
                JSONObject entry = new JSONObject();
                try {
                    entry.put("path", path);
                    entry.put("name", baseName(path));
                    entry.put("kind", kindOf(path));
                    entry.put("language", languageOf(path));
                } catch (Exception ignored) { }
                out.put(entry);
            }
        }
        return out;
    }

    private static JSONObject questionOf(JSONObject page) {
        JSONArray records = page.optJSONArray("records");
        if (records == null) return null;
        for (int i = records.length() - 1; i >= 0; i--) {
            JSONObject record = records.optJSONObject(i);
            if (record == null) continue;
            JSONObject event = record.optJSONObject("event");
            if (event == null) continue;
            JSONObject data = event.optJSONObject("data");
            if (data == null) continue;
            JSONObject question = data.optJSONObject("question");
            if (question != null) return question;
        }
        return null;
    }

    private static JSONObject normalizeUsage(JSONArray records) {
        // 用量汇总交给 Host 的 projections；这里返回空对象让界面走兜底显示。
        return new JSONObject();
    }

    // ===== 小工具 =====

    private static String value(Map<String, String> params, String key) {
        String value = params.get(key);
        return value == null ? "" : value;
    }

    private static String clip(String text, int limit) {
        if (text == null) return "";
        String value = text.trim();
        if (value.length() <= limit) return value;
        return value.substring(0, limit) + "…（已省略）";
    }

    private static String baseName(String path) {
        if (path == null || path.isEmpty()) return "";
        String normalized = path.replace('\\', '/');
        while (normalized.endsWith("/")) normalized = normalized.substring(0, normalized.length() - 1);
        int index = normalized.lastIndexOf('/');
        return index < 0 ? normalized : normalized.substring(index + 1);
    }

    private static String parentOf(String relative) {
        String normalized = relative.replace('\\', '/');
        int index = normalized.lastIndexOf('/');
        return index < 0 ? "" : normalized.substring(0, index);
    }

    private static String projectNameOf(String cwd) {
        if (cwd == null || cwd.isEmpty()) return "";
        return baseName(cwd);
    }

    private static String kindOf(String name) {
        String lower = name.toLowerCase(java.util.Locale.ROOT);
        if (lower.endsWith(".png") || lower.endsWith(".jpg") || lower.endsWith(".jpeg")
                || lower.endsWith(".gif") || lower.endsWith(".webp") || lower.endsWith(".bmp")) {
            return "image";
        }
        return "text";
    }

    private static String languageOf(String name) {
        int dot = name.lastIndexOf('.');
        if (dot < 0) return "";
        String ext = name.substring(dot + 1).toLowerCase(java.util.Locale.ROOT);
        if ("java".equals(ext)) return "java";
        if ("kt".equals(ext)) return "kotlin";
        if ("js".equals(ext) || "mjs".equals(ext) || "cjs".equals(ext)) return "javascript";
        if ("ts".equals(ext)) return "typescript";
        if ("py".equals(ext)) return "python";
        if ("cs".equals(ext)) return "csharp";
        if ("json".equals(ext)) return "json";
        if ("md".equals(ext)) return "markdown";
        if ("xml".equals(ext)) return "xml";
        if ("html".equals(ext)) return "html";
        if ("css".equals(ext)) return "css";
        if ("sh".equals(ext) || "bash".equals(ext)) return "shell";
        if ("yml".equals(ext) || "yaml".equals(ext)) return "yaml";
        if ("ps1".equals(ext)) return "powershell";
        return ext;
    }

    private static String toolLabel(String name) {
        if (isPresent(name)) return "呈递文件";
        if ("Read".equals(name)) return "读取";
        if ("Write".equals(name)) return "写入";
        if ("Edit".equals(name)) return "修改";
        if ("Bash".equals(name)) return "命令";
        if ("Grep".equals(name)) return "搜索";
        if ("Glob".equals(name)) return "查找文件";
        if ("WebSearch".equals(name)) return "联网搜索";
        if ("WebFetch".equals(name)) return "打开网页";
        if ("Task".equals(name) || "Agent".equals(name)) return "子任务";
        return name;
    }

    /** 从工具参数里挑一句最有信息量的说明。 */
    private static String describeToolCall(String name, Object rawArguments) {
        JSONObject args = null;
        if (rawArguments instanceof JSONObject) {
            args = (JSONObject) rawArguments;
        } else if (rawArguments instanceof String) {
            try {
                args = new JSONObject((String) rawArguments);
            } catch (Exception ignored) {
                return clipOneLine((String) rawArguments, 120);
            }
        }
        if (args == null) return "";
        String[] order = {"description", "file_path", "path", "notebook_path",
                "command", "pattern", "query", "url", "prompt", "name", "subagent_type", "skill"};
        for (String key : order) {
            String value = args.optString(key, "");
            if (value == null || value.trim().isEmpty()) continue;
            return clipOneLine(value, "command".equals(key) ? 160 : 120);
        }
        return clipOneLine(args.toString(), 100);
    }

    private static String clipOneLine(String text, int limit) {
        String value = text == null ? "" : text.replaceAll("\\s+", " ").trim();
        if (value.length() <= limit) return value;
        return value.substring(0, limit) + "…";
    }
}
