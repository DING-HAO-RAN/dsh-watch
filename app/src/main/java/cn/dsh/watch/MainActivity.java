package cn.dsh.watch;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import cn.dsh.remote.RemoteAccount;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * DSH 手表客户端主界面。
 *
 * 页面用「重建整屏」的方式切换：手表上每屏内容都很小，重建比维护视图差异更不容易出错。
 * 所有网络调用都通过 Api 回到主线程后再重建，因此不存在跨线程改视图的问题。
 */
public class MainActivity extends Activity {
    /** 会话消息的自动刷新间隔；手表上过于频繁会明显耗电。 */
    private static final long SESSION_REFRESH_MS = 4_000L;
    /** 会话列表的自动刷新间隔。 */
    private static final long LIST_REFRESH_MS = 10_000L;
    /** 计划与任务页的自动刷新间隔。 */
    private static final long PLAN_REFRESH_MS = 5_000L;

    private WatchUi ui;
    private Store store;
    private Api api;
    private Discovery discovery;

    private final List<Api.Session> sessions = new ArrayList<>();
    private final List<Api.Project> projects = new ArrayList<>();
    private final List<Api.Ask> pending = new ArrayList<>();
    private final List<Api.Message> messages = new ArrayList<>();
    private final List<Api.Step> steps = new ArrayList<>();
    private Api.Usage usage;

    /** 会话页的展示模式：全部步骤 / 只看对话。 */
    private boolean showAllSteps = true;
    /** 当前项目分组（空串表示「全部会话」）。 */
    private String currentProject = "";
    /** 翻页：当前这批最早的 seq，以及是否还有更早的历史。 */
    private long currentBeforeSeq;
    private boolean currentHasMore;
    /** 上一次成功渲染的内容指纹，用于避免无变化时重建整屏（闪烁的根因）。 */
    private int lastContentSignature;

    private String currentSessionId = "";
    private String currentSessionTitle = "";
    private Api.Ask currentAsk;
    private boolean currentRunning;
    /** 当前会话的 Agent 模式、是否还能切换，以及当前权限。 */
    private String currentAgentPreset = "";
    private boolean currentAgentPresetSelectable;
    private String currentPermissionPreset = "";
    private boolean loadingSession;
    /** 正在加载的会话 id：同一个会话的定时刷新与手动刷新只允许一个请求在途。 */
    private String sessionRequestId = "";
    private String currentParent = "", currentChildMode = "";
    private int sessionGeneration;
    private boolean refreshQueued, refreshRequired;
    private boolean liveRefreshPosted;

    private boolean onSessionPage;
    private boolean destroyed;
    /**
     * 正在编辑（发消息 / 打字回答）时暂停自动刷新。
     *
     * 会话页每 4 秒重建一次整屏；若此时用户正在输入，重建会把输入框连同已输入的内容一起丢掉。
     */
    private boolean editing;
    /**
     * 用户刚触摸/滚动过的时间戳。
     *
     * 自动刷新虽然会保留滚动位置，但「重建整屏」本身就会让正在看的内容跳动一下；
     * 用户随手一滑时尤其明显。因此在最近一次交互后的静默窗口内跳过刷新，
     * 让阅读和滑动不被打断。
     */
    private long lastInteractionAt;
    /** 交互后暂停刷新的时长：足够覆盖一次连续滑动。 */
    private static final long INTERACTION_QUIET_MS = 2_500L;
    /** 下次重建整屏时是否回到顶部。 */
    private boolean resetScrollOnNextRender;
    /** 标记「刚从会话页返回」，用于让会话列表回顶部。 */
    private boolean returningFromSession;

    private final android.os.Handler refresh = new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable syncLive = () -> {
        liveRefreshPosted = false;
        if (!destroyed && onSessionPage && !editing && this.menuOverlay == null && !currentSessionId.isEmpty())
            loadSession(currentSessionId, true, true);
    };
    private final Runnable sessionTicker = new Runnable() {
        @Override
        public void run() {
            if (destroyed || !onSessionPage) return;
            // 正在输入、或用户刚滑过，就跳过本次刷新，避免重建把界面顶掉。
            if (!editing && menuOverlay == null && !recentlyTouched()) loadSession(currentSessionId, true);
            refresh.postDelayed(this, SESSION_REFRESH_MS);
        }
    };
    private final Runnable listTicker = new Runnable() {
        @Override
        public void run() {
            if (destroyed || !onListPage()) return;
            if (!recentlyTouched()) loadSessions(true, false);
            refresh.postDelayed(this, LIST_REFRESH_MS);
        }
    };
    /** 子任务页的自动刷新：子智能体的状态变化很快，用会话页同样的节奏。 */
    private final Runnable subagentTicker = new Runnable() {
        @Override
        public void run() {
            if (destroyed || !onSubagentPage) return;
            if (!recentlyTouched()) loadSubagents(true);
            refresh.postDelayed(this, SESSION_REFRESH_MS);
        }
    };
    /** 计划页的自动刷新：任务状态变化没那么频繁，稍慢一点省电。 */
    private final Runnable planTicker = new Runnable() {
        @Override
        public void run() {
            if (destroyed || !onPlanPage) return;
            if (!recentlyTouched()) loadPlan(true);
            refresh.postDelayed(this, PLAN_REFRESH_MS);
        }
    };

    /** 最近是否刚发生过触摸/滚动。 */
    private boolean recentlyTouched() {
        return System.currentTimeMillis() - lastInteractionAt < INTERACTION_QUIET_MS;
    }

    /**
     * 分发触摸事件时记一笔交互时间，并在这里判定横向手势。
     *
     * 手势必须在这一层判定：子层的 ScrollView 会先消费触摸，挂在页面容器上的
     * 监听器收不到完整的横向滑动，左滑会被当成纵向滚动。
     */
    @Override
    public boolean dispatchTouchEvent(MotionEvent event) {
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_MOVE
                || action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_SCROLL) {
            lastInteractionAt = System.currentTimeMillis();
        }
        // 操作菜单已打开时不做手势判定，避免与面板内的点击冲突。
        if (menuOverlay == null && gesture != null && currentPage != null
                && (documents == null || !documents.zoomed)) {
            boolean consumed = gesture.onTouch(currentPage, event);
            if (consumed) {
                // 横向手势已消费本次事件：补一个取消事件给子视图，避免它们停在按下态。
                MotionEvent cancel = MotionEvent.obtain(event);
                cancel.setAction(MotionEvent.ACTION_CANCEL);
                super.dispatchTouchEvent(cancel);
                cancel.recycle();
                return true;
            }
        }
        return super.dispatchTouchEvent(event);
    }

    /** 诊断用：把手势判定过程写入 logcat（tag=dshwatch）。 */
    private void debugLog(String message) {
        android.util.Log.d("dshwatch", message);
    }

    /** 手势识别器（与设备密度相关，延迟初始化）。 */
    private WatchUi.HorizontalGesture gesture;
    /** 当前页面的手势回调持有者。 */
    private WatchUi.Page currentPage;
    /**
     * 当前操作菜单的遮罩。
     *
     * 菜单是否打开只看这个引用，不再等退出动画的结束回调去清布尔值：页面重建或
     * 视图被提前移除时动画可能收不到结束回调，旧写法会让左右滑永久失效。
     */
    private View menuOverlay;
    private long startupAt;

    private void recordFirstSync(WatchUi.Page visible) {
        if (startupAt == 0 || visible == null) return;
        long started = startupAt;
        startupAt = 0;
        visible.root.postOnAnimation(() -> android.util.Log.i("DshStartup",
                "first_sync_ms=" + (android.os.SystemClock.elapsedRealtime() - started)));
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        startupAt = android.os.SystemClock.elapsedRealtime();
        ui = new WatchUi(this);
        store = new Store(this);
        // 主题与圆屏优化必须在建任何页面之前应用：它们决定颜色常量与安全区，
        // 晚一步就会先画一屏旧样式再跳变。
        WatchUi.applyTheme(store.theme());
        WatchUi.roundOptimized = store.roundOptimized();
        api = new Api();
        discovery = new Discovery();
        // 允许从外部带入地址与配对码（例如电脑端生成一条命令让手表直接配对），
        // 省去在手表小键盘上输入 IP 的麻烦。
        applyIntentExtras(getIntent());
        Store.Device currentDevice = store.current();
        if (currentDevice != null && currentDevice.isRemote() && currentDevice.valid() && loadRemoteAccount() != null) {
            prepareCurrentDevice();
            currentSessionId = store.lastSession();
            if (currentSessionId.isEmpty()) showSessionList();
            else showSession(currentSessionId);
            return;
        }
        // 升级后若还停在旧中继设备，优先切到账号下最近使用的 remote 主机；没有则自动同步。
        Store.Device remoteDevice = null;
        for (Store.Device item : store.devices()) {
            if (item.isRemote() && item.valid()) { remoteDevice = item; break; }
        }
        if (remoteDevice != null && loadRemoteAccount() != null) {
            store.useDevice(remoteDevice);
            prepareCurrentDevice();
            currentSessionId = store.lastSession();
            if (currentSessionId.isEmpty()) showSessionList();
            else showSession(currentSessionId);
        } else {
            startRemoteImport(true);
        }
    }

    /**
     * 启动时按当前设备类型准备好通道。
     *
     * 远程设备没有局域网地址，必须先把 RemoteBridge 挂到 Api 上，
     * 否则第一屏的会话列表会走 HTTP 而必然失败。
     */
    private void prepareCurrentDevice() {
        Store.Device device = store.current();
        if (device == null || !device.isRemote()) {
            api.setRemoteBridge(null);
            return;
        }
        if (bridgeFor(device) == null) return;
        JSONObject list = store.lastSession().isEmpty() ? snapshot("recentProjects") : null;
        if (list != null && store.lastSession().isEmpty()) {
            sessions.clear();
            projects.clear();
            sessions.addAll(Api.parseSessions(list));
            hasMoreProjects = list.optBoolean("hasMoreProjects");
            projects.addAll(Api.parseProjects(list));
            cachedList = true;
        }
    }

    private boolean cachedList, cachedPage, expandedList, hasMoreProjects;
    private int listRequest;
    private RemoteBridge loadingListFrom;
    private boolean loadingExpanded;
    private String snapshotScope() {
        return remoteDeviceBase + "/" + (remoteAccount == null ? "" : remoteAccount.deviceId());
    }

    private JSONObject snapshot(String key) {
        android.content.SharedPreferences prefs = getSharedPreferences("preview", MODE_PRIVATE);
        if (!snapshotScope().equals(prefs.getString("scope", ""))) return null;
        try { return new JSONObject(prefs.getString(key, "")); }
        catch (Exception ignored) { return null; }
    }

    private void saveSnapshot(String key, JSONObject value) {
        android.content.SharedPreferences prefs = getSharedPreferences("preview", MODE_PRIVATE);
        String scope = snapshotScope();
        android.content.SharedPreferences.Editor change = prefs.edit();
        if (!scope.equals(prefs.getString("scope", ""))) change.clear();
        if ("page".equals(key)) {
            try {
                JSONObject preview = new JSONObject();
                for (String field : new String[]{"id", "title", "parentId", "subagentMode", "running", "usage"})
                    preview.put(field, value.opt(field));
                JSONArray rows = value.optJSONArray("messages");
                JSONArray recent = new JSONArray();
                if (rows != null) for (int i = Math.max(0, rows.length() - 12); i < rows.length(); i++) {
                    JSONObject row = rows.optJSONObject(i);
                    if (row == null || (row.optString("text").isEmpty()
                            && (row.optJSONArray("files") == null || row.optJSONArray("files").length() == 0))) continue;
                    recent.put(new JSONObject().put("kind", "message").put("role", row.optString("role"))
                            .put("seq", row.optLong("seq")).put("files", row.optJSONArray("files"))
                            .put("text", cut(row.optString("text"), 1800)));
                }
                value = preview.put("steps", recent);
            } catch (Exception ignored) { return; }
        }
        String json = value.toString();
        change.putString("scope", scope).putString(key, json.length() <= 384000 ? json : "").apply();
    }

    /**
     * Activity 已存在时再次 `am start` 会走这里，而不是 onCreate。
     *
     * 不接住它的话，第二次带参数启动会被完全忽略——表现是「命令执行了但手表没反应」，
     * 因为旧的 Activity 还在，onCreate 不会再执行。
     */
    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        applyIntentExtras(intent);
        if (hasPendingPairing()) showConnect();
    }

    /** 当前是否有待用的配对参数（地址与配对码都齐）。 */
    private boolean hasPendingPairing() {
        return !pendingHost.isEmpty() && !pendingCode.isEmpty();
    }

    /**
     * 读取启动参数并预填设置页。
     *
     * 支持 `--es host <地址>`（可含端口或 https://）、`--ei port <端口>`、
     * `--es code <配对码>`，便于从电脑上用一条 adb 命令把配对信息送到手表，
     * 省去在小键盘上输入。
     */
    private void applyIntentExtras(Intent intent) {
        if (intent == null) return;
        String host = intent.getStringExtra("host");
        String code = intent.getStringExtra("code");
        int port = intent.getIntExtra("port", 0);
        if (host != null && !host.trim().isEmpty()) {
            pendingHost = host.trim();
            // 只给了主机名而另给了端口时，合成 host:port 再交给统一解析。
            if (port > 0 && port <= 65535 && pendingHost.indexOf(':') < 0 && !pendingHost.contains("://")) {
                pendingHost = pendingHost + ":" + port;
            }
            pendingCode = code == null ? "" : code.trim();
        }
        // autopair：带上就免去再点一次「配对并连接」，便于用 adb 一次性配好。
        if (intent.getBooleanExtra("autopair", false) && !pendingHost.isEmpty() && !pendingCode.isEmpty()) {
            autoPair = true;
        }
    }

    /**
     * 校验两个输入框并开始配对。
     *
     * 抽成方法是为了让「配对并连接」按钮与 autopair 启动参数走同一条路径——
     * 两处各写一遍校验迟早会不一致。
     */
    private void pairNow(EditText hostField, EditText codeField, TextView status) {
        String address = hostField.getText().toString().trim();
        String code = codeField.getText().toString().trim();
        if (address.isEmpty()) {
            status.setTextColor(WatchUi.WARN);
            status.setText("请先填写地址");
            return;
        }
        if (code.isEmpty()) {
            status.setTextColor(WatchUi.WARN);
            status.setText("请填写电脑上显示的 6 位配对码");
            return;
        }
        Store.Endpoint endpoint = Store.parse(address, DEFAULT_RELAY_PORT);
        if (endpoint == null) {
            status.setTextColor(WatchUi.DANGER);
            status.setText("地址格式不对，示例：192.168.1.121 或 https://abc.com");
            return;
        }
        status.setTextColor(WatchUi.MUTED);
        status.setText("正在配对…");
        tryPair(endpoint, code, status);
    }

    /** 延迟执行（配对需要等界面挂上以后再发请求）。 */
    private void postDelayed(final Runnable action, long delayMs) {
        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(new Runnable() {
            @Override
            public void run() {
                if (!destroyed) action.run();
            }
        }, delayMs);
    }

    private String pendingHost = "";
    private String pendingCode = "";
    /** 启动参数要求直接配对（见 applyIntentExtras）。 */
    private boolean autoPair = false;
    /** 一键配对进行中（界面据此显示「取消」而不是「重试」）。 */
    private boolean quickPairing = false;

    /** 读 JSON 字符串字段，缺失或为 null 时给空串。 */
    private static String textOf(JSONObject object, String key) {
        if (object == null) return "";
        String value = object.optString(key, "");
        return value == null ? "" : value;
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        if (documents != null) documents.close();
        refresh.removeCallbacksAndMessages(null);
        discovery.cancel();
        if (remoteBridge != null) {
            remoteBridge.closeQuietly();
            remoteBridge = null;
            remoteDeviceBase = "";
            api.setRemoteBridge(null);
        }
        super.onDestroy();
    }

    /**
     * 把新页面装进窗口并启用。
     *
     * 重建整屏会丢掉滚动位置，而会话页与会话列表都会定时自动刷新——不保留的话
     * 用户根本没法往下翻（列表有几十条，翻一屏就被弹回顶部）。因此这里默认记住
     * 旧页面的滚动位置并还原；确实需要回到顶部时调用 {@link #resetScroll()}。
     */
    private void render(WatchUi.Page page) {
        // setContentView 会移除旧的菜单遮罩；引用必须一起清掉，否则左右滑会一直被禁用。
        menuOverlay = null;
        currentPage = page;
        if (gesture == null) {
            gesture = new WatchUi.HorizontalGesture(getResources().getDisplayMetrics().density);
        }
        int restore = resetScrollOnNextRender ? 0 : currentScroll();
        resetScrollOnNextRender = false;
        setContentView(page.root);
        if (pendingScrollToBottom) {
            pendingScrollToBottom = false;
            // 等布局完成再滚，否则内容高度还是 0、滚不到底。
            page.scroll.post(() -> page.scroll.post(page::scrollToBottom));
            return;
        }
        page.scroll.post(() -> page.scroll.scrollTo(0, restore));
    }

    /** 下一次渲染后滚到底部（进入会话时用，便于直接看到最新结果）。 */
    private void scrollToBottomAfterRender() {
        pendingScrollToBottom = true;
    }

    private boolean pendingScrollToBottom;

    /** 下一次重建时回到顶部（换页时用，避免带着上一页的偏移）。 */
    private void resetScroll() {
        resetScrollOnNextRender = true;
    }

    /** 读取当前屏幕上那个 ScrollView 的滚动位置。 */
    private int currentScroll() {
        View root = getWindow().getDecorView().findViewById(android.R.id.content);
        if (root instanceof android.view.ViewGroup) {
            android.view.ViewGroup group = (android.view.ViewGroup) root;
            for (int i = 0; i < group.getChildCount(); i++) {
                View child = group.getChildAt(i);
                if (child instanceof android.view.ViewGroup) {
                    android.view.ViewGroup frame = (android.view.ViewGroup) child;
                    for (int j = 0; j < frame.getChildCount(); j++) {
                        View inner = frame.getChildAt(j);
                        if (inner instanceof android.widget.ScrollView) {
                            return ((android.widget.ScrollView) inner).getScrollY();
                        }
                    }
                }
            }
        }
        return 0;
    }

    // ---------------------------------------------------------- 设置 / 连接页

    /** 默认的局域网中继端口。 */
    private static final int DEFAULT_RELAY_PORT = 19390;

    /** 当前配置对应的请求根地址（形如 http://192.168.1.121:19390 或 https://host）。 */
    private String baseUrl() {
        // 远程设备的 base 是 `remote://<hostDeviceId>`，不是可解析的 host:port，
        // 必须原样交给 Api（它按前缀分流到远程通道）。
        String raw = store.base();
        if (raw != null && raw.startsWith("remote://")) return raw;
        Store.Endpoint endpoint = Store.parse(raw, DEFAULT_RELAY_PORT);
        if (endpoint == null) return "";
        // url("") 会拼出以 / 结尾的根地址，供 Api 直接拼接路径。
        return endpoint.url("/").replaceAll("/$", "");
    }

    /**
     * 设置页：配置要连接的设备（局域网或公网）。
     *
     * 从会话页左滑菜单的「设置」进入，未配对时也作为首次连接页使用。
     */
    /** 设置页：全部走 ds-harness-remote 插件；旧中继地址与配对码入口已移除。 */
    private void showConnect() {
        onSessionPage = false;
        onRemotePage = false;
        onFilePage = false;
        onSubagentPage = false;
        onPlanPage = false;
        editing = false;
        WatchUi.Page page = ui.page();
        Store.Device active = store.current();
        boolean remoteActive = active != null && active.isRemote() && active.valid();
        ui.heading(page, "设置", remoteActive ? "remote 已连接" : "通过 remote 插件连接电脑");

        LinearLayout current = ui.card();
        current.addView(ui.text("当前连接", 11, WatchUi.ACCENT));
        String shown = remoteActive ? ("远程 · " + (active.label.isEmpty() ? active.deviceId : active.label)) : "尚未连接";
        TextView address = ui.text(shown, 12, WatchUi.FG);
        address.setPadding(0, ui.dp(5), 0, 0);
        current.addView(address);
        if (!remoteAccountName().isEmpty()) {
            current.addView(ui.text("账号 " + remoteAccountName(), 10, WatchUi.MUTED));
        }
        ui.add(page, current, 0, 10);

        ui.divider(page);
        ui.add(page, ui.text("远程连接（仅 ds-harness-remote）", 11, WatchUi.MUTED), 0, 6);
        if (store.hasRemoteAccount()) {
            ui.add(page, ui.row("远程账号", remoteAccountName().isEmpty() ? "已登录" : remoteAccountName(),
                    this::showRemoteHosts), 0, 6);
            ui.add(page, ui.row("同步本机电脑账号", "局域网发现后在电脑上确认", () -> startRemoteImport(true)),
                    0, 6);
        } else {
            ui.add(page, ui.row("从电脑导入 remote 账号", "自动查找同一局域网里的交接助手",
                    () -> startRemoteImport(true)), 0, 6);
            ui.add(page, ui.row("手动登录远程账号", "备选方式", this::showRemoteLogin), 0, 6);
        }
        ui.add(page, ui.text("会话、文件、终端与提问都经 remote 插件加密通道传输；"
                + "旧中继服务器不再参与连接。", 10, WatchUi.MUTED), 0, 8);

        List<Store.Device> remembered = store.devices();
        boolean anyRemote = false;
        for (Store.Device item : remembered) if (item.isRemote() && item.valid()) anyRemote = true;
        if (anyRemote) {
            ui.add(page, ui.text("已记住的远程主机", 11, WatchUi.MUTED), 0, 6);
            String currentBase = store.base();
            for (final Store.Device device : remembered) {
                if (!device.isRemote() || !device.valid()) continue;
                boolean isActive = device.base.equals(currentBase);
                String title = device.label.isEmpty() ? device.deviceId : device.label;
                String subtitle = "remote · " + device.remoteServer;
                ui.add(page, ui.row(title, subtitle, () -> switchToDevice(device)), 0, isActive ? 8 : 6);
            }
        }

        ui.divider(page);
        ui.add(page, ui.text("外观", 11, WatchUi.MUTED), 0, 6);
        final boolean light = store.theme().equals(Theme.LIGHT);
        ui.add(page, ui.row("界面主题", light ? "浅色 · 点一下切回深色" : "深色 · 点一下切到浅色",
                () -> {
                    store.setTheme(light ? Theme.DARK : Theme.LIGHT);
                    WatchUi.applyTheme(store.theme());
                    showConnect();
                }), 0, 6);
        final boolean round = store.roundOptimized();
        ui.add(page, ui.row("圆屏优化",
                round ? "已开启 · 内容避开圆弧" : "已关闭 · 方屏可用满整屏",
                () -> {
                    store.setRoundOptimized(!round);
                    WatchUi.roundOptimized = store.roundOptimized();
                    showConnect();
                }), 0, 8);

        if (store.hasRemoteAccount()) {
            ui.add(page, ui.button("重新查找并同步 remote 账号", true, () -> startRemoteImport(true)), 0, 8);
            ui.add(page, ui.button("退出远程账号", false, this::logoutRemoteAccount), 0, 8);
        } else {
            ui.add(page, ui.button("自动查找局域网并导入", true, () -> startRemoteImport(true)), 0, 8);
        }
        if (remoteActive) {
            ui.add(page, ui.button("返回会话", false, () -> {
                if (currentSessionId.isEmpty()) showSessionList();
                else showSession(currentSessionId);
            }), 0, 6);
        }
        render(page);
    }

    private void showLegacyConnect() {
        onSessionPage = false;
        WatchUi.Page page = ui.page();
        ui.heading(page, "设置", store.paired() ? "当前已连接" : "填写电脑地址与配对码");

        if (store.paired()) {
            LinearLayout current = ui.card();
            current.addView(ui.text("当前连接", 11, WatchUi.ACCENT));
            // 远程设备的 base 是内部标识（remote://…），给用户看名字更有意义。
            Store.Device active = store.current();
            String shown = active == null ? store.base()
                    : (active.isRemote() ? ("远程 · " + active.label) : store.base());
            TextView address = ui.text(shown, 12, WatchUi.FG);
            address.setPadding(0, ui.dp(5), 0, 0);
            current.addView(address);
            ui.add(page, current, 0, 10);
        }

        // ---- 远程主机：经 ds-harness-remote 插件，不依赖局域网 ----
        ui.divider(page);
        ui.add(page, ui.text("远程连接", 11, WatchUi.MUTED), 0, 6);
        if (store.hasRemoteAccount()) {
            String accountName = remoteAccountName();
            ui.add(page, ui.row("远程账号", accountName.isEmpty() ? "已登录" : accountName,
                    this::showRemoteHosts), 0, 6);
        } else {
            ui.add(page, ui.row("登录远程账号", "不在同一网络时用这个",
                    this::showRemoteLogin), 0, 6);
        }
        ui.add(page, ui.text("远程连接经账号服务器转发，电脑不在局域网也能用；"
                + "需要在电脑上安装并登录 ds-harness-remote 插件。", 10, WatchUi.MUTED), 0, 10);

        // ---- 已记住的设备：直接切换，不必重新配对 ----
        final List<Store.Device> remembered = store.devices();
        if (remembered.size() > 0) {
            ui.add(page, ui.text("已记住的设备", 11, WatchUi.MUTED), 0, 6);
            String currentBase = store.base();
            for (final Store.Device device : remembered) {
                boolean active = device.base.equals(currentBase);
                String kind;
                String subtitle;
                if (device.isRemote()) {
                    kind = "远程";
                    subtitle = kind + " · " + device.remoteServer;
                } else {
                    kind = device.isPublic() ? "公网" : "局域网";
                    subtitle = kind + " · " + device.base;
                }
                String title = device.label.isEmpty() ? device.base : device.label;
                ui.add(page, ui.row(title, subtitle, () -> switchToDevice(device)), 0, active ? 8 : 6);
            }
            ui.add(page, ui.text("点一条可直接切过去，不用重新配对。", 10, WatchUi.MUTED), 0, 10);
        }

        // ---- 外观：主题与圆屏优化 ----
        ui.divider(page);
        ui.add(page, ui.text("外观", 11, WatchUi.MUTED), 0, 6);

        boolean light = store.theme().equals(Theme.LIGHT);
        ui.add(page, ui.row("界面主题", light ? "浅色 · 点一下切回深色" : "深色 · 点一下切到浅色",
                () -> {
                    store.setTheme(light ? Theme.DARK : Theme.LIGHT);
                    WatchUi.applyTheme(store.theme());
                    showConnect();
                }), 0, 6);

        boolean round = store.roundOptimized();
        ui.add(page, ui.row("圆屏优化",
                round ? "已开启 · 内容避开圆弧" : "已关闭 · 方屏可用满整屏",
                () -> {
                    store.setRoundOptimized(!round);
                    WatchUi.roundOptimized = store.roundOptimized();
                    showConnect();
                }), 0, 10);
        ui.add(page, ui.text("圆屏优化开启时按圆形内接矩形留边，内容不会被圆弧切掉；"
                + "方屏手表或偏好满屏可以关掉。", 10, WatchUi.MUTED), 0, 0);
        // ---- 一键配对：手表主动找局域网里的中继，电脑上确认即可 ----
        ui.add(page, ui.button("一键配对", true, () -> startQuickPair(page)), 0, 8);

        ui.divider(page);

        final EditText hostField = new EditText(this);
        hostField.setHint("地址，如 192.168.1.121 或 https://xxx.com");
        String currentBase = store.base();
        hostField.setText(pendingHost.isEmpty() ? (currentBase.startsWith("remote://") ? "" : currentBase) : pendingHost);
        hostField.setTextSize(13);
        hostField.setTextColor(WatchUi.FG);
        hostField.setHintTextColor(WatchUi.MUTED);
        hostField.setSingleLine(true);
        hostField.setBackground(ui.surface(WatchUi.SURFACE, 14));
        hostField.setPadding(ui.dp(10), ui.dp(9), ui.dp(10), ui.dp(9));
        ui.add(page, hostField, 0, 8);

        final EditText codeField = new EditText(this);
        codeField.setHint("6 位配对码");
        codeField.setText(pendingCode);
        codeField.setTextSize(16);
        codeField.setTextColor(WatchUi.FG);
        codeField.setHintTextColor(WatchUi.MUTED);
        codeField.setSingleLine(true);
        codeField.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        codeField.setBackground(ui.surface(WatchUi.SURFACE, 14));
        codeField.setPadding(ui.dp(10), ui.dp(9), ui.dp(10), ui.dp(9));
        ui.add(page, codeField, 0, 10);

        final TextView status = ui.text("", 12, WatchUi.MUTED);
        status.setPadding(ui.dp(4), ui.dp(4), ui.dp(4), ui.dp(4));
        ui.add(page, status, 0, 8);

        ui.add(page, ui.button("自动查找局域网", false, () -> {
            status.setTextColor(WatchUi.MUTED);
            status.setText("正在查找…请保持电脑上的中继运行");
            discovery.listen(found -> {
                if (destroyed) return;
                if (found.isEmpty()) {
                    status.setTextColor(WatchUi.WARN);
                    status.setText("没找到，请确认手表和电脑连的是同一个 WiFi，或手填地址");
                    return;
                }
                Discovery.Found first = found.get(0);
                // 广播里带端口，直接写成 host:port 存进统一地址字段。
                hostField.setText(first.host + ":" + first.port);
                status.setTextColor(WatchUi.OK);
                status.setText("找到中继：" + first.host + "（如不对可手动修改）");
            });
        }), 0, 8);

        ui.add(page, ui.button("配对并连接", true, () -> {
            pairNow(hostField, codeField, status);
        }), 0, 8);

        // 带 autopair 启动时直接连线，免去在手表上再点一次。
        if (autoPair) {
            autoPair = false;
            status.setTextColor(WatchUi.MUTED);
            status.setText("正在按启动参数配对…");
            postDelayed(() -> pairNow(hostField, codeField, status), 300);
        }

        if (store.paired()) {
            ui.add(page, ui.button("断开连接", false, this::disconnect), 0, 8);
            ui.add(page, ui.button("返回会话", false, () -> {
                if (currentSessionId.isEmpty()) showSessionList();
                else showSession(currentSessionId);
            }), 0, 0);
        }
        ui.add(page, ui.text("一键配对会发广播找同一 WiFi 下的电脑，电脑上点「同意」即可，"
                + "地址与令牌自动导入。也可手动填地址与配对码：局域网 IP 或公网地址（https://…）。",
                10, WatchUi.MUTED), 0, 0);


        render(page);
        hostField.requestFocus();
    }

    /** 切换到一台已记住的设备。 */
    private void switchToDevice(final Store.Device device) {
        if (device == null || !device.valid()) {
            showToast(device != null && device.isRemote()
                    ? "远程主机信息不完整，请重新选择一次" : "这台设备的令牌已失效，请重新配对");
            return;
        }
        store.useDevice(device);
        // 换设备等同于换了一个世界：会话、展开状态、列表指纹全部要清，
        // 否则会上一条设备的展开卡片套在新设备的内容上。
        clearSessionState();
        if (device.isRemote()) {
            prepareCurrentDevice();
        } else {
            api.setRemoteBridge(null);
        }
        showToast("已切换到 " + (device.label.isEmpty() ? device.base : device.label));
        showSessionList();
    }

    /** 清空与「当前这台设备」绑定的会话状态。 */
    private void clearSessionState() {
        sessionGeneration++;
        refreshQueued = refreshRequired = false;
        sessionRequestId = "";
        cachedList = cachedPage = expandedList = hasMoreProjects = false;
        listRequest++;
        loadingListFrom = null;
        sessions.clear();
        projects.clear();
        pending.clear();
        currentSessionId = "";
        currentSessionTitle = "";
        currentAsk = null;
        currentRunning = false;

        currentBeforeSeq = 0;
        currentHasMore = false;
        currentProject = "";
        steps.clear();
        openGroups.clear();
        openRows.clear();
        lastListSignature = 0;
    }

    /** 手表上弹一个短提示（没有 Toast 时降级为日志）。 */
    private void showToast(String message) {
        try {
            android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_SHORT).show();
        } catch (Exception ignored) {
            // 某些手表系统禁用了 Toast，忽略即可。
        }
    }

    // ------------------------------------------------------------ 远程账号

    /** 远程账号凭据（存在 Store 里，跨启动保留）。 */
    private RemoteAccount remoteAccount;
    private RemoteBridge remoteBridge;
    /** 远程主机列表页的临时状态。 */
    private boolean onRemotePage;
    private String remoteBindingSecret = "";
    private String remoteBindingWatchId = "";
    private String remoteHelperHostId = "";
    private boolean remoteImporting;

    /** 从存档恢复远程账号；没有存档时返回 null。 */
    private RemoteAccount loadRemoteAccount() {
        if (remoteAccount != null) return remoteAccount;
        String json = store.remoteAccountJson();
        if (json == null || json.isEmpty()) return null;
        try {
            JSONObject saved = new JSONObject(json);
            RemoteAccount account = new RemoteAccount(
                    saved.optString("serverUrl", RemoteAccount.DEFAULT_SERVER));
            account.restore(saved.optString("deviceId", ""), saved.optString("accessToken", ""),
                    saved.optString("refreshToken", ""),
                    saved.optLong("accessTokenExpiresAt", 0L),
                    saved.optLong("refreshTokenExpiresAt", 0L),
                    saved.optString("account", ""));
            remoteBindingSecret = saved.optString("bindingSecret", "");
            remoteBindingWatchId = saved.optString("watchId", "");
            remoteHelperHostId = saved.optString("helperHostId", "");
            String privateKey = saved.optString("privateKey", "");
            String publicKey = saved.optString("publicKey", "");
            if (!privateKey.isEmpty() && !publicKey.isEmpty()) {
                account.setLocalKeys(cn.dsh.remote.Bytes.unb64u(privateKey), publicKey);
            }
            // 后台自动刷新令牌后立即写回，否则下次启动拿着已轮换作废的旧 refreshToken 会直接失效。
            account.setTokenListener(this::saveRemoteAccount);
            remoteAccount = account;
            return account;
        } catch (Exception error) {
            return null;
        }
    }

    /** 保存远程账号（含本机密钥，令牌轮换后必须立刻写回）。 */
    private void saveRemoteAccount(RemoteAccount account) {
        if (account == null) return;
        JSONObject saved = new JSONObject();
        try {
            saved.put("serverUrl", account.serverUrl());
            saved.put("deviceId", account.deviceId());
            saved.put("accessToken", account.accessToken());
            saved.put("refreshToken", account.refreshTokenValue());
            saved.put("accessTokenExpiresAt", account.accessTokenExpiresAt());
            saved.put("refreshTokenExpiresAt", account.refreshTokenExpiresAt());
            saved.put("account", account.account());
            saved.put("privateKey", account.localPrivateKey() == null
                    ? "" : cn.dsh.remote.Bytes.b64u(account.localPrivateKey()));
            saved.put("publicKey", account.localPublicKey() == null ? "" : account.localPublicKey());
            saved.put("bindingSecret", remoteBindingSecret);
            saved.put("watchId", remoteBindingWatchId);
            saved.put("helperHostId", remoteHelperHostId);
        } catch (Exception ignored) {
            // 字段都是字符串与数字。
        }
        store.setRemoteAccountJson(saved.toString());
    }

    private String remoteAccountName() {
        RemoteAccount account = loadRemoteAccount();
        if (account == null) return "";
        String name = account.account();
        return name == null ? "" : name;
    }

    private int remoteImportGeneration;

    private void logoutRemoteAccount() {
        remoteImportGeneration++;
        remoteImporting = false;
        discovery.cancel();
        store.setRemoteAccountJson("");
        getSharedPreferences("preview", MODE_PRIVATE).edit().clear().apply();
        getSharedPreferences("documents", MODE_PRIVATE).edit().clear().apply();
        cachedPage = cachedList = false;
        store.forgetRemoteDevices();
        remoteAccount = null;
        remoteBindingSecret = "";
        remoteBindingWatchId = "";
        remoteHelperHostId = "";
        if (remoteBridge != null) remoteBridge.closeQuietly();
        remoteBridge = null;
        remoteDeviceBase = "";
        api.setRemoteBridge(null);
        clearSessionState();
        showConnect();
    }

    private void showRemoteImportProgress(String title, String subtitle, String message) {
        onRemotePage = true;
        onSessionPage = false;
        onFilePage = false;
        onSubagentPage = false;
        onPlanPage = false;
        editing = true;
        WatchUi.Page page = ui.page();
        ui.heading(page, title, subtitle);
        ui.add(page, ui.text(message, 12, WatchUi.MUTED), 0, 12);
        ui.add(page, ui.button("取消到设置", false, () -> {
            remoteImportGeneration++;
            remoteImporting = false;
            discovery.cancel();
            showConnect();
        }), 0, 0);
        resetScroll();
        render(page);
    }

    private void showRemoteImportError(String message, final boolean allowBind) {
        remoteImporting = false;
        onRemotePage = true;
        onSessionPage = false;
        editing = true;
        WatchUi.Page page = ui.page();
        ui.heading(page, "remote 账号同步", "没有完成");
        ui.add(page, ui.text(message, 12, WatchUi.WARN), 0, 10);
        ui.add(page, ui.button("重试", true, () -> startRemoteImport(allowBind)), 0, 8);
        ui.add(page, ui.button("手动登录 remote 账号", false, this::showRemoteLogin), 0, 6);
        ui.add(page, ui.button("返回设置", false, this::showConnect), 0, 0);
        resetScroll();
        render(page);
    }

    /**
     * 自动导入本机已登录的 remote 插件账号。
     *
     * 首次需要在电脑上点一次「是」；确认后手表会保存专属客户端密钥和绑定密钥，
     * 之后由交接助手自动同步，不再需要输入地址、配对码或密码。
     */
    private void startRemoteImport(final boolean allowBind) {
        final int generation = ++remoteImportGeneration;
        remoteImporting = true;
        discovery.cancel();
        discovery = new Discovery();
        showRemoteImportProgress("导入 remote 账号", "正在查找局域网里的电脑",
                "请确认手表与电脑在同一 WiFi，且电脑上的 DSH 已登录 Remote 插件…");
        discovery.listen(new Discovery.Callback() {
            @Override public void onFound(List<Discovery.Found> services) {
                if (destroyed || !remoteImporting || generation != remoteImportGeneration) return;
                Discovery.Found chosen = null;
                Discovery.Account chosenAccount = null;
                for (Discovery.Found helper : services) {
                    for (Discovery.Account account : helper.accounts) {
                        if (chosen == null) { chosen = helper; chosenAccount = account; }
                        if (!remoteHelperHostId.isEmpty()
                                && remoteHelperHostId.equals(account.hostDeviceId)) {
                            chosen = helper; chosenAccount = account; break;
                        }
                    }
                    if (chosen != null && chosenAccount != null
                            && remoteHelperHostId.equals(chosenAccount.hostDeviceId)) break;
                }
                if (chosen == null || chosenAccount == null) {
                    showRemoteImportError("没有在局域网里找到已登录 ds-harness-remote 的电脑。\n"
                            + "请确认电脑上的交接助手和 DSH Remote 插件都在运行，然后重试。", allowBind);
                    return;
                }
                final Discovery.Found helper = chosen;
                final Discovery.Account account = chosenAccount;
                boolean hasBinding = !remoteBindingSecret.isEmpty() && !remoteBindingWatchId.isEmpty();
                if (hasBinding && store.hasRemoteAccount()
                        && (remoteHelperHostId.isEmpty() || remoteHelperHostId.equals(account.hostDeviceId))) {
                    resumeRemoteAccount(helper, account, false, false, generation);
                } else if (hasBinding && !store.hasRemoteAccount()
                        && (remoteHelperHostId.isEmpty() || remoteHelperHostId.equals(account.hostDeviceId))) {
                    resumeRemoteAccount(helper, account, true, false, generation);
                } else if (allowBind) {
                    bindRemoteAccount(helper, account, generation);
                } else {
                    showRemoteImportError("这台手表还没有在这台电脑上确认过。", allowBind);
                }
            }
        });
    }

    private void bindRemoteAccount(final Discovery.Found helper, final Discovery.Account account,
                                   final int generation) {
        showRemoteImportProgress("导入 remote 账号", "已找到 " + safeName(helper.name, account.hostName),
                "正在请电脑确认这次导入…\n确认一次后，以后会自动同步。");
        new Thread(() -> {
            try {
                byte[][] keys = cn.dsh.remote.X25519.generateKeyPair();
                String publicKey = cn.dsh.remote.Bytes.b64u(keys[1]);
                JSONObject req = new JSONObject();
                req.put("watchId", store.deviceId());
                req.put("name", android.os.Build.MODEL == null ? "DSH 手表" : android.os.Build.MODEL);
                req.put("model", android.os.Build.MODEL == null ? "" : android.os.Build.MODEL);
                req.put("clientPublicKey", publicKey);
                req.put("clientVersion", "1.0.0");
                JSONObject first = RemoteHandoff.requestBind(helper.host, helper.port, req);
                String requestId = Api.text(first, "requestId");
                if (requestId.isEmpty()) throw new java.io.IOException("交接助手没有返回请求编号");
                long deadline = System.currentTimeMillis() + 130_000L;
                JSONObject result;
                while (true) {
                    if (destroyed || !remoteImporting || generation != remoteImportGeneration) return;
                    if (System.currentTimeMillis() > deadline) throw new java.io.IOException("电脑上尚未确认，已超时");
                    result = RemoteHandoff.result(helper.host, helper.port, requestId);
                    String state = Api.text(result, "state");
                    if ("approved".equals(state)) break;
                    if ("denied".equals(state)) {
                        String message = Api.text(result, "error");
                        throw new java.io.IOException(message.isEmpty() ? "电脑上拒绝了这次导入" : message);
                    }
                    try { Thread.sleep(900L); } catch (InterruptedException ignored) { return; }
                }
                saveImportedBundle(result, keys[0], publicKey, helper, account);
                finishRemoteImport(generation);
            } catch (Exception error) {
                failRemoteImport(generation, true, error);
            }
        }, "remote-bind").start();
    }

    private void resumeRemoteAccount(final Discovery.Found helper, final Discovery.Account account,
                                     final boolean reissue, final boolean retryBind, final int generation) {
        if (reissue) {
            showRemoteImportProgress("同步 remote 账号", "已找到 " + safeName(helper.name, account.hostName),
                    "正在用这台手表的绑定密钥领取新的客户端凭据…");
        } else {
            showRemoteImportProgress("同步 remote 账号", "已找到 " + safeName(helper.name, account.hostName),
                    "正在向本机 remote 插件同步主机信息…");
        }
        new Thread(() -> {
            try {
                boolean doReissue = reissue;
                RemoteAccount local = loadRemoteAccount();
                if (!doReissue && local != null) {
                    try {
                        // 账号仍有效时只同步主机信息；仅当续期失败或被吊销才重新领取一套手表专属凭据。
                        local.ensureAccessToken();
                        saveRemoteAccount(local);
                    } catch (Exception expired) {
                        doReissue = true;
                    }
                } else if (local == null) {
                    doReissue = true;
                }
                JSONObject req = new JSONObject();
                req.put("watchId", remoteBindingWatchId);
                req.put("bindingSecret", remoteBindingSecret);
                req.put("hostDeviceId", account.hostDeviceId);
                req.put("reissue", doReissue);
                byte[] newPrivate = null;
                String newPublic = "";
                if (doReissue) {
                    byte[][] keys = cn.dsh.remote.X25519.generateKeyPair();
                    newPrivate = keys[0];
                    newPublic = cn.dsh.remote.Bytes.b64u(keys[1]);
                    req.put("clientPublicKey", newPublic);
                    req.put("clientVersion", "1.0.0");
                }
                JSONObject result = RemoteHandoff.resume(helper.host, helper.port, req);
                if (doReissue) {
                    saveImportedBundle(result, newPrivate, newPublic, helper, account);
                } else {
                    applyResumedHost(result, helper, account);
                }
                finishRemoteImport(generation);
            } catch (Exception error) {
                String message = error.getMessage() == null ? "" : error.getMessage();
                if (!retryBind && message.contains("尚未在电脑上确认")) {
                    if (generation == remoteImportGeneration && remoteImporting && !destroyed) {
                        bindRemoteAccount(helper, account, generation);
                    }
                } else {
                    failRemoteImport(generation, true, error);
                }
            }
        }, "remote-resume").start();
    }

    private void applyResumedHost(JSONObject result, Discovery.Found helper, Discovery.Account account)
            throws Exception {
        JSONObject host = result.optJSONObject("host");
        String hostId = host == null ? account.hostDeviceId : Api.text(host, "deviceId");
        if (hostId.isEmpty()) hostId = account.hostDeviceId;
        String hostName = host == null ? account.hostName : Api.text(host, "name");
        if (hostName.isEmpty()) hostName = account.hostName;
        String hostKey = host == null ? account.hostPublicKey : Api.text(host, "publicKey");
        if (hostKey.isEmpty()) hostKey = account.hostPublicKey;
        String serverUrl = Api.text(result, "serverUrl");
        if (serverUrl.isEmpty()) serverUrl = account.serverUrl;
        store.rememberRemoteHost(hostId, hostName, serverUrl, hostKey,
                hostName.isEmpty() ? helper.name : hostName);
        remoteHelperHostId = hostId;
        RemoteAccount loaded = loadRemoteAccount();
        if (loaded != null) saveRemoteAccount(loaded);
    }

    /** 保存交接助手返回的专用客户端凭据；私钥只写手表本地存储。 */
    private void saveImportedBundle(JSONObject bundle, byte[] privateKey, String publicKey,
                                    Discovery.Found helper, Discovery.Account account) throws Exception {
        String serverUrl = Api.text(bundle, "serverUrl");
        if (serverUrl.isEmpty()) serverUrl = account.serverUrl;
        String deviceId = Api.text(bundle, "clientDeviceId");
        String accessToken = Api.text(bundle, "accessToken");
        String refreshToken = Api.text(bundle, "refreshToken");
        if (deviceId.isEmpty() || accessToken.isEmpty() || refreshToken.isEmpty()) {
            throw new java.io.IOException("交接助手返回的账号凭据不完整");
        }
        String secret = Api.text(bundle, "bindingSecret");
        if (secret.isEmpty()) secret = remoteBindingSecret;
        JSONObject saved = new JSONObject();
        saved.put("serverUrl", serverUrl);
        saved.put("deviceId", deviceId);
        saved.put("accessToken", accessToken);
        saved.put("refreshToken", refreshToken);
        saved.put("accessTokenExpiresAt", bundle.optLong("accessTokenExpiresAt", 0L));
        saved.put("refreshTokenExpiresAt", bundle.optLong("refreshTokenExpiresAt", 0L));
        String accountName = Api.text(bundle, "account");
        if (accountName.isEmpty()) accountName = account.account;
        saved.put("account", accountName);
        saved.put("privateKey", cn.dsh.remote.Bytes.b64u(privateKey));
        saved.put("publicKey", publicKey);
        remoteBindingWatchId = store.deviceId();
        remoteBindingSecret = secret;
        JSONObject host = bundle.optJSONObject("host");
        String hostId = host == null ? "" : Api.text(host, "deviceId");
        if (hostId.isEmpty()) hostId = account.hostDeviceId;
        String hostName = host == null ? "" : Api.text(host, "name");
        if (hostName.isEmpty()) hostName = account.hostName;
        String hostKey = host == null ? "" : Api.text(host, "publicKey");
        if (hostKey.isEmpty()) hostKey = account.hostPublicKey;
        remoteHelperHostId = hostId;
        saved.put("watchId", remoteBindingWatchId);
        saved.put("bindingSecret", remoteBindingSecret);
        saved.put("helperHostId", remoteHelperHostId);
        if (remoteBridge != null) remoteBridge.closeQuietly();
        remoteBridge = null;
        remoteDeviceBase = "";
        api.setRemoteBridge(null);
        remoteAccount = null;
        store.setRemoteAccountJson(saved.toString());
        store.rememberRemoteHost(hostId, hostName, serverUrl, hostKey, hostName);
    }

    private void finishRemoteImport(final int generation) {
        runOnUiThread(() -> {
            if (destroyed || generation != remoteImportGeneration || !remoteImporting) return;
            remoteImporting = false;
            onRemotePage = false;
            editing = false;
            Store.Device device = store.current();
            if (device == null || !device.isRemote()) {
                showRemoteImportError("导入完成但没有找到可用的远程主机，请重试。", true);
                return;
            }
            clearSessionState();
            if (remoteBridge != null) {
                remoteBridge.closeQuietly();
                remoteBridge = null;
                remoteDeviceBase = "";
                api.setRemoteBridge(null);
            }
            prepareCurrentDevice();
            showToast("remote 账号已同步");
            showSessionList();
        });
    }

    private void failRemoteImport(final int generation, final boolean allowBind, final Exception error) {
        runOnUiThread(() -> {
            if (destroyed || generation != remoteImportGeneration) return;
            showRemoteImportError("导入失败：" + friendlyRemote(error), allowBind);
        });
    }

    private static String safeName(String a, String b) {
        if (a != null && !a.trim().isEmpty()) return a.trim();
        if (b != null && !b.trim().isEmpty()) return b.trim();
        return "电脑";
    }

    /** 为当前远程设备准备通道。 */
    private RemoteBridge bridgeFor(Store.Device device) {
        RemoteAccount account = loadRemoteAccount();
        if (account == null || device == null || !device.isRemote()) return null;
        if (remoteBridge != null && device.base.equals(remoteDeviceBase)) return remoteBridge;
        if (remoteBridge != null) remoteBridge.closeQuietly();
        remoteBridge = new RemoteBridge(account, device.deviceId, device.hostPublicKey,
                device.remoteServer, device.label, "1.0.0");
        RemoteBridge source = remoteBridge;
        source.feed.listener = (id, active) -> refresh.post(() -> {
            if (destroyed || remoteBridge != source || !onSessionPage || !id.equals(currentSessionId)) return;
            if (Boolean.FALSE.equals(active) && currentRunning) collapseProcess();
            if (active != null) currentRunning = active;
            if (!editing && !liveRefreshPosted) {
                liveRefreshPosted = true;
                refresh.postDelayed(syncLive, 300);
            }
        });
        remoteDeviceBase = device.base;
        api.setRemoteBridge(remoteBridge);
        return remoteBridge;
    }

    private String remoteDeviceBase = "";

    /** 远程账号登录页。 */
    private void showRemoteLogin() {
        onRemotePage = true;
        onSessionPage = false;
        onFilePage = false;
        onSubagentPage = false;
        onPlanPage = false;
        editing = false;
        WatchUi.Page page = ui.page();
        ui.heading(page, "远程账号", "登录后可连不在局域网的主机");

        final EditText serverField = new EditText(this);
        serverField.setHint("服务器地址（默认 dsh.r2049.cn）");
        serverField.setText(RemoteAccount.DEFAULT_SERVER);
        serverField.setTextSize(12);
        serverField.setTextColor(WatchUi.FG);
        serverField.setHintTextColor(WatchUi.MUTED);
        serverField.setSingleLine(true);
        serverField.setBackground(ui.surface(WatchUi.SURFACE, 14));
        serverField.setPadding(ui.dp(10), ui.dp(8), ui.dp(10), ui.dp(8));
        ui.add(page, serverField, 0, 8);

        final EditText emailField = new EditText(this);
        emailField.setHint("账号（邮箱）");
        emailField.setTextSize(12);
        emailField.setTextColor(WatchUi.FG);
        emailField.setHintTextColor(WatchUi.MUTED);
        emailField.setSingleLine(true);
        emailField.setBackground(ui.surface(WatchUi.SURFACE, 14));
        emailField.setPadding(ui.dp(10), ui.dp(8), ui.dp(10), ui.dp(8));
        ui.add(page, emailField, 0, 8);

        final EditText passwordField = new EditText(this);
        passwordField.setHint("密码");
        passwordField.setTextSize(12);
        passwordField.setTextColor(WatchUi.FG);
        passwordField.setHintTextColor(WatchUi.MUTED);
        passwordField.setSingleLine(true);
        passwordField.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        passwordField.setBackground(ui.surface(WatchUi.SURFACE, 14));
        passwordField.setPadding(ui.dp(10), ui.dp(8), ui.dp(10), ui.dp(8));
        ui.add(page, passwordField, 0, 8);

        final TextView status = ui.text("", 11, WatchUi.MUTED);
        status.setPadding(ui.dp(2), ui.dp(4), ui.dp(2), ui.dp(4));
        ui.add(page, status, 0, 6);

        ui.add(page, ui.button("登录", true, () -> {
            final String server = serverField.getText().toString().trim();
            final String email = emailField.getText().toString().trim();
            final String password = passwordField.getText().toString();
            if (email.isEmpty() || password.isEmpty()) {
                status.setTextColor(WatchUi.WARN);
                status.setText("请填写账号与密码");
                return;
            }
            status.setTextColor(WatchUi.MUTED);
            status.setText("正在登录…");
            new Thread(() -> {
                try {
                    RemoteAccount account = new RemoteAccount(
                            server.isEmpty() ? RemoteAccount.DEFAULT_SERVER : server);
                    account.setTokenListener(this::saveRemoteAccount);
                    account.loginWithPassword(email, password);
                    remoteBindingSecret = "";
                    remoteBindingWatchId = "";
                    remoteHelperHostId = "";
                    remoteAccount = null;
                    saveRemoteAccount(account);
                    runOnUiThread(() -> {
                        if (destroyed) return;
                        remoteAccount = account;
                        showRemoteHosts();
                    });
                } catch (Exception error) {
                    runOnUiThread(() -> {
                        if (destroyed) return;
                        status.setTextColor(WatchUi.WARN);
                        status.setText("登录失败：" + friendlyRemote(error));
                    });
                }
            }).start();
        }), 0, 8);

        ui.add(page, ui.button("返回设置", false, this::showConnect), 0, 0);
        ui.add(page, ui.text("账号密码只用于登录本机设备；令牌保存在手表本地，不会写进日志。"
                + "自建服务器请填写完整地址。", 10, WatchUi.MUTED), 0, 8);
        render(page);
    }

    /** 远程主机列表页。 */
    private void showRemoteHosts() {
        onRemotePage = true;
        onSessionPage = false;
        onFilePage = false;
        onSubagentPage = false;
        onPlanPage = false;
        editing = false;
        WatchUi.Page page = ui.page();
        ui.heading(page, "远程主机", "选择要连接的那台电脑");

        final RemoteAccount account = loadRemoteAccount();
        if (account == null) {
            ui.add(page, ui.text("尚未登录远程账号", 12, WatchUi.WARN), 0, 10);
            ui.add(page, ui.button("去登录", true, this::showRemoteLogin), 0, 0);
            render(page);
            return;
        }

        final LinearLayout listCard = ui.card();
        listCard.addView(ui.text("正在读取主机列表…", 11, WatchUi.MUTED));
        ui.add(page, listCard, 0, 8);

        ui.add(page, ui.button("刷新", false, this::showRemoteHosts), 0, 8);
        ui.add(page, ui.button("退出远程账号", false, this::logoutRemoteAccount), 0, 8);
        ui.add(page, ui.button("返回设置", false, this::showConnect), 0, 0);
        render(page);

        new Thread(() -> {
            try {
                account.ensureAccessToken();
                final List<RemoteAccount.HostDevice> hosts = account.listHosts();
                saveRemoteAccount(account);
                runOnUiThread(() -> {
                    if (destroyed || !onRemotePage) return;
                    listCard.removeAllViews();
                    if (hosts.isEmpty()) {
                        listCard.addView(ui.text("账号下还没有主机。请在电脑上安装并登录 ds-harness-remote 插件。",
                                11, WatchUi.MUTED));
                        return;
                    }
                    listCard.addView(ui.text("共 " + hosts.size() + " 台", 11, WatchUi.ACCENT));
                    for (final RemoteAccount.HostDevice host : hosts) {
                        LinearLayout row = new LinearLayout(MainActivity.this);
                        row.setOrientation(LinearLayout.VERTICAL);
                        row.setPadding(0, ui.dp(6), 0, ui.dp(6));
                        TextView title = ui.text(host.name, 12, WatchUi.FG);
                        row.addView(title);
                        String subtitle = host.platform;
                        if (!host.harnessVersion.isEmpty()) subtitle += " · DSH " + host.harnessVersion;
                        row.addView(ui.text(subtitle, 10, WatchUi.MUTED));
                        row.setOnClickListener(v -> connectRemoteHost(host));
                        listCard.addView(row);
                    }
                });
            } catch (Exception error) {
                runOnUiThread(() -> {
                    if (destroyed) return;
                    listCard.removeAllViews();
                    listCard.addView(ui.text("读取失败：" + friendlyRemote(error), 11, WatchUi.WARN));
                });
            }
        }).start();
    }

    /** 连接一台远程主机：取公钥、记住、切过去。 */
    private void connectRemoteHost(final RemoteAccount.HostDevice host) {
        WatchUi.Page page = ui.page();
        ui.heading(page, "连接中", host.name);
        ui.add(page, ui.text("正在获取主机公钥并建立加密通道…", 11, WatchUi.MUTED), 0, 10);
        render(page);

        final RemoteAccount account = loadRemoteAccount();
        new Thread(() -> {
            try {
                String publicKey = account.hostIdentityKey(host.deviceId);
                saveRemoteAccount(account);
                // 先把设备记下来并建好通道，再切界面；否则第一屏列表会因通道未就绪而空白。
                store.rememberRemoteHost(host.deviceId, host.name, account.serverUrl(),
                        publicKey, host.name);
                Store.Device device = store.current();
                RemoteBridge bridge = device == null ? null : bridgeFor(device);
                if (bridge != null) bridge.connect();
                runOnUiThread(() -> {
                    if (destroyed) return;
                    // 离开远程页必须清掉标记，否则 onListPage() 恒为 false，
                    // 列表回调会被当成「已离开」而整片丢弃（表现为一直空白）。
                    onRemotePage = false;
                    clearSessionState();
                    showSessionList();
                });
            } catch (Exception error) {
                runOnUiThread(() -> {
                    if (destroyed) return;
                    WatchUi.Page fail = ui.page();
                    ui.heading(fail, "连接失败", host.name);
                    ui.add(fail, ui.text(friendlyRemote(error), 12, WatchUi.WARN), 0, 10);
                    ui.add(fail, ui.button("重试", true, () -> connectRemoteHost(host)), 0, 8);
                    ui.add(fail, ui.button("返回", false, this::showRemoteHosts), 0, 0);
                    render(fail);
                });
            }
        }).start();
    }

    /** 把远程异常翻成用户能看懂的话。 */
    private static String friendlyRemote(Exception error) {
        String message = error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
        if (error instanceof java.net.UnknownHostException) return "找不到服务器地址";
        if (error instanceof java.net.SocketTimeoutException) return "连接超时，请检查网络";
        if (message.contains("AUTH_INVALID") || message.contains("DEVICE_REVOKED")) {
            return "远程账号已失效，请在设置里重新同步或登录";
        }
        if (message.contains("HOST_OFFLINE")) return "这台电脑不在线";
        if (message.contains("MEMBERSHIP_REQUIRED")) return "这个账号无权连接该主机";
        if (message.contains("RATE_LIMITED")) return "电脑端请求太频繁，请稍后重试";
        return message;
    }

    /**
     * 一键配对：找局域网里的中继 → 请它在电脑上弹确认 → 拿到令牌 → 自动记下这台设备。
     *
     * 与「输入配对码」的区别只是获取令牌的方式：决定权都在电脑端
     * （用户要在弹出的框里点同意），手表不能自己把自己配上。
     */
    private void startQuickPair(WatchUi.Page page) {
        quickPairing = true;
        showPairingProgress("正在局域网里寻找电脑…");
        discovery.listen(found -> {
            if (destroyed || !quickPairing) return;
            if (found.isEmpty()) {
                quickPairing = false;
                showPairingProgress("没找到。请确认手表与电脑在同一个 WiFi，且电脑上的中继已启动。");
                return;
            }
            // 优先选已经配对过设备的那台（大概率就是用户常用的电脑）。
            Discovery.Found target = found.get(0);
            requestPairingFrom(target);
        });
    }

    /** 向指定中继发起配对请求，并轮询用户在电脑上的决定。 */
    private void requestPairingFrom(final Discovery.Found target) {
        final String base = "http://" + target.host + ":" + target.port;
        showPairingProgress("已找到 " + (target.name.isEmpty() ? target.host : target.name)
                + "\n正在请电脑确认…\n（请在电脑上看到提示后点「是」）");

        JSONObject body = new JSONObject();
        try {
            body.put("name", android.os.Build.MODEL == null ? "手表" : android.os.Build.MODEL);
            // 设备标识：中继用它认出「这台手表」，勾过「保存为常用设备」后不再弹窗。
            body.put("deviceId", store.deviceId());
        } catch (Exception ignored) {
            // 仅字符串，不会失败。
        }

        api.post(base, "/api/pair/request", "", body, result -> {
            if (destroyed || !quickPairing) return;
            if (!result.ok) {
                quickPairing = false;
                showPairingProgress("请求配对失败：" + result.error);
                return;
            }
            String requestId = Api.text(result.value, "requestId");
            if (requestId.isEmpty()) {
                quickPairing = false;
                showPairingProgress("配对响应缺少请求号");
                return;
            }
            pollPairingResult(base, target, requestId, 0);
        });
    }

    /** 轮询配对结果（最多约 45 秒，给用户足够时间在电脑上点确认）。 */
    private void pollPairingResult(final String base, final Discovery.Found target,
                                   final String requestId, final int attempt) {
        if (destroyed || !quickPairing) return;
        if (attempt > 45) {
            quickPairing = false;
            showPairingProgress("等待确认超时。可以在电脑上重开一次，或用配对码方式。");
            return;
        }
        postDelayed(() -> api.get(base, "/api/pair/result?id=" + Api.urlEncode(requestId), "",
                result -> {
                    if (destroyed || !quickPairing) return;
                    String state = result.ok ? Api.text(result.value, "state") : "";
                    if ("approved".equals(state)) {
                        String grant = Api.text(result.value, "grant");
                        exchangeGrant(base, target, grant);
                        return;
                    }
                    if ("denied".equals(state)) {
                        quickPairing = false;
                        showPairingProgress("电脑上拒绝了这次配对。如果还想连，请再点一次。");
                        return;
                    }
                    if ("expired".equals(state)) {
                        quickPairing = false;
                        showPairingProgress("这次请求已失效，请再点一次一键配对。");
                        return;
                    }
                    pollPairingResult(base, target, requestId, attempt + 1);
                }), 1000);
    }

    /** 用户已同意：用一次性票据换令牌，并记住这台设备。 */
    private void exchangeGrant(final String base, final Discovery.Found target, final String grant) {
        JSONObject body = new JSONObject();
        try {
            body.put("grant", grant);
        } catch (Exception ignored) {
            // 仅字符串，不会失败。
        }
        api.post(base, "/api/pair", "", body, result -> {
            if (destroyed) return;
            quickPairing = false;
            if (!result.ok) {
                showPairingProgress("换取令牌失败：" + result.error);
                return;
            }
            String token = Api.text(result.value, "token");
            if (token.isEmpty()) {
                showPairingProgress("配对响应缺少令牌");
                return;
            }
            String address = target.host + ":" + target.port;
            // 记成一台可切换的设备；同名电脑下次直接切，不用再配对。
            store.rememberDevice(address, token,
                    target.name.isEmpty() ? "" : target.name);
            // 配对响应里同时给了公网地址：一并记下，出门时不必重配。
            store.rememberAlternate(address, Api.text(result.value, "publicUrl"), store.deviceId());
            currentSessionId = "";
            currentSessionTitle = "";
            currentAsk = null;
            steps.clear();
            showToast("配对成功：" + (target.name.isEmpty() ? address : target.name));
            showSessionList();
        });
    }

    /** 一键配对过程中的进度页（只需简单反馈，不必每帧重绘整屏）。 */
    private void showPairingProgress(String message) {
        if (destroyed) return;
        onSessionPage = false;
        WatchUi.Page page = ui.page();
        ui.heading(page, "一键配对", "");
        LinearLayout card = ui.card();
        TextView text = ui.text(message, 12, WatchUi.FG);
        card.addView(text);
        ui.add(page, card, 6, 10);
        if (quickPairing) {
            ui.add(page, ui.button("取消", false, () -> {
                quickPairing = false;
                discovery.cancel();
                showConnect();
            }), 0, 0);
        } else {
            ui.add(page, ui.button("重试", true, () -> {
                quickPairing = true;
                showPairingProgress("正在局域网里寻找电脑…");
                discovery.listen(found -> {
                    if (destroyed || !quickPairing) return;
                    if (found.isEmpty()) {
                        quickPairing = false;
                        showPairingProgress("没找到。请确认手表与电脑在同一个 WiFi，且电脑上的中继已启动。");
                        return;
                    }
                    Discovery.Found target = found.get(0);
                    requestPairingFrom(target);
                });
            }), 0, 8);
            ui.add(page, ui.button("改用手动填写", false, this::showConnect), 0, 0);
        }
        render(page);
    }

    /** 用给定地址与配对码完成配对。 */
    private void tryPair(Store.Endpoint endpoint, String code, TextView status) {
        JSONObject body = new JSONObject();
        try {
            body.put("code", code);
        } catch (Exception ignored) {
            // 仅数字内容，不会失败
        }
        String root = endpoint.url("/").replaceAll("/$", "");
        api.post(root, "/api/pair", "", body, result -> {
            if (destroyed) return;
            if (!result.ok) {
                status.setTextColor(WatchUi.DANGER);
                status.setText(result.error);
                return;
            }
            String token = textOf(result.value, "token");
            if (token.isEmpty()) {
                status.setTextColor(WatchUi.DANGER);
                status.setText("配对响应缺少令牌");
                return;
            }
            // 记成一台可切换的设备（同一地址会覆盖，不会堆重复项）。
            store.rememberDevice(endpoint.display(), token, "");
            // 配对响应同时给了局域网与公网两条入口，一并记下。
            store.rememberAlternate(endpoint.display(), Api.text(result.value, "publicUrl"), store.deviceId());
            currentSessionId = "";
            currentSessionTitle = "";
            currentAsk = null;
            steps.clear();
            status.setTextColor(WatchUi.OK);
            status.setText("配对成功，正在载入会话…");
            showSessionList();
        });
    }

    // ------------------------------------------------------------ 会话列表页

    /**
     * 进入会话列表页（首次进入或从别处返回时调用）。
     *
     * 这里只负责渲染与安排定时刷新，**不**直接触发列表请求——请求结果回来后会自己
     * 决定要不要重绘。此前写成「渲染 + 强制请求」，而请求回调又会调用本方法，
     * 形成每轮都重建整屏的循环，屏幕因此持续上下抽动。
     */
    private void showSessionList() {
        if (remoteBridge != null) remoteBridge.feed.select("");
        onSessionPage = false;
        // 列表页是「远程页 / 连接页」之外的正常主界面，进来就把这些标记清掉，
        // 否则 onListPage() 恒为 false，所有列表回调都会被丢弃。
        onRemotePage = false;
        // 从会话页返回时回到列表顶部；列表自身的定时刷新则由 render() 保持位置。
        if (returningFromSession) {
            resetScroll();
            returningFromSession = false;
        }
        refresh.removeCallbacks(listTicker);
        loadingSession = sessions.isEmpty() && projects.isEmpty();
        renderSessionListPage();

        // 进列表页说明已经连上中继了：顺手同步一次公网地址。
        syncPublicAddress();

        // 首次进入需要真实数据；已有数据时后台静默刷新即可。
        if (sessions.isEmpty() && projects.isEmpty()) {
            loadSessions(false, true);
        } else {
            loadSessions(true, false);
        }
        refresh.postDelayed(listTicker, LIST_REFRESH_MS);
    }

    /**
     * 同步当前中继的公网地址。
     *
     * cloudflared 的临时地址每次重启都会变，如果手表只记着配对那一刻的地址，
     * 中继重启后就再也连不上了。这里用**不需要令牌**的 /api/identity 取最新地址：
     * 走局域网连上时能顺便拿到公网入口，走公网连上时则确认自己记的那条仍然有效。
     * 失败静默处理——这只是锦上添花，不能影响正常使用。
     */
    private void syncPublicAddress() {
        if (!store.paired()) return;
        final String current = store.base();
        if (current.startsWith("remote://")) return;
        api.get(baseUrl(), "/api/identity", store.token(), result -> {
            if (destroyed || !result.ok || result.value == null) return;
            String publicUrl = Api.text(result.value, "publicUrl");
            if (publicUrl.isEmpty()) return;
            // 当前用的就是这条公网地址：无需改动。
            if (publicUrl.equals(current)) return;
            store.rememberAlternate(current, publicUrl, "");
        });
    }

    /**
     * 当前地址连不上时，自动试这台设备的另一个入口。
     *
     * 同一台电脑的局域网与公网地址共用一个令牌：在家、在外应该都能连上。
     * 以前只认「当前那一条」，一旦换了网络（IP 变了、公网域名换了）就只剩
     * 「连不上电脑」——用户只能手动改地址。这里自动在两条之间切换，
     * 切成功后把这条提升为当前地址，后续请求就走它。
     *
     * @param onDone 切成功后回调（通常用于重试原请求）；失败不回调。
     */
    private void tryAlternateEndpoint(final Runnable onDone) {
        if (!store.paired()) return;
        final String current = store.base();
        String alternate = store.alternateFor(current);
        if (alternate.isEmpty() || alternate.equals(current)) return;

        api.get(alternate, "/api/identity", store.token(), result -> {
            if (destroyed || !result.ok || result.value == null) return;
            // 确认这个入口连的是同一台中继（服务标识一致）才切，避免连到别处。
            String service = Api.text(result.value, "service");
            if (!service.startsWith("dsh-watch-relay")) return;

            store.switchBase(alternate, current);
            showToast("已切换到另一个地址：" + alternate);
            if (onDone != null) onDone.run();
        });
    }

    /** 只渲染当前列表页，不发请求、不安排定时器。 */
    private void renderSessionListPage() {
        WatchUi.Page page = ui.page();
        if (currentProject.isEmpty()) {
            renderProjectList(page);
        } else {
            renderProjectSessions(page);
        }
        // 手势：在会话列表里右滑回到项目列表，左滑打开操作菜单。
        page.setOnSwipeRight(() -> {
            if (!currentProject.isEmpty()) {
                currentProject = "";
                resetScroll();
                showSessionList();
            }
        });
        page.setOnSwipeLeft(() -> showActionMenu(menuForProjects()));
        render(page);
    }

    /**
     * 首屏：按当前分类方式显示。
     *
     * 三种分类共用同一个「分组 + 点进去看会话」的骨架，差别只在分组键与排序：
     * - workspace：按工作目录分组，组名是目录最后一段；
     * - time：按「今天 / 昨天 / 本周 / 本月 / 更早」分组；
     * - status：按「进行中 / 已完成」分组，进行中的排在最前面。
     *
     * 无论哪种分类，**正在运行与等待回答的组一律置顶**——手表第一屏只有几条，
     * 用户最关心的是「哪件事还在跑」。
     */
    private void renderProjectList(WatchUi.Page page) {
        String mode = store.listMode();
        String title = "workspace".equals(mode) ? "工作区" : ("time".equals(mode) ? "按时间" : "进行状态");
        ui.heading(page, title, cachedList ? "上次列表 · 等待同步" : loadingSession ? "正在刷新…" : "点一组看它的会话");

        if (pending.size() > 0) {
            ui.add(page, pendingNotice(), 0, 10);
        }

        List<Api.Project> groups = groupSessions(mode);

        if (groups.isEmpty()) {
            ui.add(page, ui.text(loadingSession ? "正在载入…" : "没有可显示的会话", 13, WatchUi.MUTED), 0, 10);
        }

        for (Api.Project project : groups) {
            String subtitle = project.sessions.size() + " 个会话";
            if (project.waiting > 0) subtitle = "待回答 · " + subtitle;
            else if (project.running > 0) subtitle = "运行中 · " + subtitle;
            if (project.updatedAt > 0) subtitle = subtitle + " · " + Api.relativeTime(project.updatedAt);
            View row = ui.row(project.project, subtitle, () -> {
                currentProject = project.project;
                resetScroll();
                showSessionList();
            });
            if (project.waiting > 0 || project.running > 0) {
                row.setBackground(ui.surface(WatchUi.SURFACE_HI, 16));
            }
            ui.add(page, row, 0, 7);
        }

        if (!expandedList && hasMoreProjects) ui.add(page, ui.button("查看全部工作区", false, () -> {
            expandedList = true;
            resetScroll();
            loadSessions(false, true);
        }), 4, 7);
        ui.add(page, ui.button("全部会话", false, () -> {
            expandedList = true;
            currentProject = ALL_SESSIONS;
            resetScroll();
            showSessionList();
        }), 4, 7);
        ui.add(page, ui.button("新建会话", false, this::createSession), 0, 7);
        ui.add(page, ui.button("断开连接", false, this::disconnect), 0, 0);
    }

    /**
     * 按当前分类方式把会话切成组。
     *
     * 返回的 Api.Project 只是复用「组名 + 会话列表 + 计数」这个结构，并不是真实项目。
     */
    private List<Api.Project> groupSessions(String mode) {
        List<Api.Project> groups = new ArrayList<>();
        if ("time".equals(mode)) {
            groups = groupByTime();
        } else if ("status".equals(mode)) {
            groups = groupByStatus();
        } else {
            groups.addAll(projects);
            // 工作区视图里同样把有事的组提到前面，其余保持按最近活动排序。
            sortGroupsRunningFirst(groups);
        }
        return groups;
    }

    /** 按最近活动时间分档。 */
    private List<Api.Project> groupByTime() {
        long now = System.currentTimeMillis();
        // 以本机时区的「今天 0 点」为基准，跨零点后分组自然跟着变。
        java.util.Calendar midnight = java.util.Calendar.getInstance();
        midnight.set(java.util.Calendar.HOUR_OF_DAY, 0);
        midnight.set(java.util.Calendar.MINUTE, 0);
        midnight.set(java.util.Calendar.SECOND, 0);
        midnight.set(java.util.Calendar.MILLISECOND, 0);
        long todayStart = midnight.getTimeInMillis();
        long day = 24L * 60 * 60 * 1000;

        String[] names = new String[] { "今天", "昨天", "最近 7 天", "最近 30 天", "更早" };
        Api.Project[] buckets = new Api.Project[names.length];
        for (int i = 0; i < names.length; i++) {
            Api.Project group = new Api.Project();
            group.project = names[i];
            buckets[i] = group;
        }
        for (Api.Session session : sessions) {
            int index;
            if (session.updatedAt >= todayStart) index = 0;
            else if (session.updatedAt >= todayStart - day) index = 1;
            else if (session.updatedAt >= todayStart - 6 * day) index = 2;
            else if (session.updatedAt >= todayStart - 29 * day) index = 3;
            else index = 4;
            Api.Project bucket = buckets[index];
            bucket.sessions.add(session);
            if (session.running) bucket.running += 1;
            if (session.waiting) bucket.waiting += 1;
            if (session.updatedAt > bucket.updatedAt) bucket.updatedAt = session.updatedAt;
        }
        List<Api.Project> groups = new ArrayList<>();
        for (Api.Project bucket : buckets) {
            if (bucket.sessions.isEmpty()) continue;
            bucket.sessions.sort((a, b) -> Long.compare(b.updatedAt, a.updatedAt));
            groups.add(bucket);
        }
        sortGroupsRunningFirst(groups);
        return groups;
    }

    /**
     * 按「进行中 / 已完成」分两档，进行中排在最前面。
     *
     * 「进行中」包含正在生成与等待回答两种状态——对用户来说两者都是「还没结束、
     * 需要我看一眼」；「已完成」是空闲且没有待答问题。
     */
    private List<Api.Project> groupByStatus() {
        Api.Project running = new Api.Project();
        running.project = "进行中";
        Api.Project done = new Api.Project();
        done.project = "已完成";
        for (Api.Session session : sessions) {
            boolean active = session.running || session.waiting;
            Api.Project bucket = active ? running : done;
            bucket.sessions.add(session);
            if (session.running) bucket.running += 1;
            if (session.waiting) bucket.waiting += 1;
            if (session.updatedAt > bucket.updatedAt) bucket.updatedAt = session.updatedAt;
        }
        List<Api.Project> groups = new ArrayList<>();
        for (Api.Project bucket : new ArrayList<>(java.util.Arrays.asList(running, done))) {
            if (bucket.sessions.isEmpty()) continue;
            bucket.sessions.sort((a, b) -> Long.compare(b.updatedAt, a.updatedAt));
            groups.add(bucket);
        }
        return groups;
    }

    /** 把「有待答 / 有运行中」的组提到前面，组间其余顺序保持不变。 */
    private static void sortGroupsRunningFirst(List<Api.Project> groups) {
        java.util.Collections.sort(groups, (a, b) -> {
            int left = (a.waiting > 0 ? 2 : 0) + (a.running > 0 ? 1 : 0);
            int right = (b.waiting > 0 ? 2 : 0) + (b.running > 0 ? 1 : 0);
            if (left != right) return right - left;
            return Long.compare(b.updatedAt, a.updatedAt);
        });
    }

    /** 「全部会话」用一个不与真实项目名冲突的哨兵值表示。 */
    private static final String ALL_SESSIONS = "\u0000all";

    /** 某个项目下的会话列表。 */
    private void renderProjectSessions(WatchUi.Page page) {
        boolean all = ALL_SESSIONS.equals(currentProject);
        List<Api.Session> visible = new ArrayList<>();
        if (all) {
            visible.addAll(sessions);
        } else {
            // 组名可能来自「按时间」「进行状态」两种分类，按当前分类重新分组取会话，
            // 否则点进「今天」会得到空列表。
            for (Api.Project group : groupSessions(store.listMode())) {
                if (!currentProject.equals(group.project)) continue;
                visible.addAll(group.sessions);
                break;
            }
        }
        // 会话列表里也把「正在跑 / 等我回答」的排到最前面：
        // 组内可能有几十个会话，按更新时间排会让正在跑的那个沉到中间。
        java.util.Collections.sort(visible, (a, b) -> {
            int left = (a.waiting ? 2 : 0) + (a.running ? 1 : 0);
            int right = (b.waiting ? 2 : 0) + (b.running ? 1 : 0);
            if (left != right) return right - left;
            return Long.compare(b.updatedAt, a.updatedAt);
        });
        String subtitle = all ? "全部 " + visible.size() + " 个" : visible.size() + " 个会话";
        ui.heading(page, all ? "全部会话" : currentProject, loadingSession ? "正在刷新…" : subtitle);

        if (pending.size() > 0) {
            ui.add(page, pendingNotice(), 0, 10);
        }

        if (visible.isEmpty()) {
            ui.add(page, ui.text("这里没有会话", 13, WatchUi.MUTED), 0, 10);
        }

        for (Api.Session session : visible) {
            String info = session.subtitle();
            if (!session.model.isEmpty()) info = info + " · " + shortModel(session.model);
            // 有子任务时把数量接在后面：不点进去也能看出哪个会话在后台干活。
            // 有子任务时省掉模型名，否则副标题折成三行、列表变得又高又难扫。
            String hint = session.subagentHint();
            if (!hint.isEmpty()) {
                info = session.subtitle() + " · " + hint;
            }
            View row = ui.row(session.title, info, () -> showSession(session.id));
            if (session.waiting) {
                // 待回答的会话加一个颜色块，扫一眼就能定位。
                row.setBackground(ui.surface(WatchUi.SURFACE_HI, 16));
            }
            ui.add(page, row, 0, 7);
        }

        ui.add(page, ui.button("返回分组", false, () -> {
            currentProject = "";
            resetScroll();
            showSessionList();
        }), 4, 7);
        ui.add(page, ui.button("新建会话", false, this::createSession), 0, 7);
        ui.add(page, ui.button("断开连接", false, this::disconnect), 0, 0);
    }

    /** 待答提示卡片，列表页与会话页共用。 */
    private View pendingNotice() {
        LinearLayout notice = ui.card();
        notice.addView(ui.text("有 " + pending.size() + " 个问题在等你回答", 13, WatchUi.WARN));
        TextView sub = ui.text("点这里直接回答", 11, WatchUi.MUTED);
        sub.setPadding(0, ui.dp(5), 0, 0);
        notice.addView(sub);
        notice.setOnClickListener(v -> showQuestion(pending.get(0)));
        notice.setFocusable(true);
        notice.setClickable(true);
        return notice;
    }

    private void clearActiveBridge() {
        if (remoteBridge != null) {
            remoteBridge.closeQuietly();
            remoteBridge = null;
        }
        remoteDeviceBase = "";
        api.setRemoteBridge(null);
    }

    private void disconnect() {
        store.clearToken();
        clearActiveBridge();
        sessions.clear();
        projects.clear();
        pending.clear();
        currentProject = "";
        showConnect();
    }

    /** 模型名太长，去掉供应商前缀这类冗余部分。 */
    static String shortModel(String model) {
        String value = model == null ? "" : model;
        return value.length() <= 18 ? value : value.substring(0, 18) + "…";
    }

    private void loadSessions(boolean silent, boolean force) {
        if (!store.paired()) return;
        RemoteBridge source = remoteBridge;
        // 只有首次加载才显示「正在刷新…」；定时刷新时不要改副标题，
        // 否则文案在「正在刷新…」与正常描述之间来回跳，屏幕看起来就在抽动。
        if (!silent) loadingSession = true;
        if (source != null && source == loadingListFrom && expandedList == loadingExpanded) return;
        loadingListFrom = source;
        loadingExpanded = expandedList;
        int request = ++listRequest;
        api.get(baseUrl(), expandedList ? "/api/sessions?all=1" : "/api/sessions", store.token(), result -> {
            if (request != listRequest) return;
            loadingListFrom = null;
            if (source != remoteBridge) return;
            loadingSession = false;
            // 必须判断「是否还在列表页」而不是「是否在会话页」：文件页、子任务页、
            // 计划页都会把 onSessionPage 置 false，只看它的话列表刷新会把这几页覆盖掉。
            if (destroyed || !onListPage()) return;
            if (!result.ok) {
                // 连不上时先自动试这台设备的另一个入口（局域网↔公网）。
                // 成功切换后会重新拉一次，用户不必自己去改地址；没有备用地址时直接展示错误。
                String alternate = store.alternateFor(store.base());
                if (!alternateTried && !alternate.isEmpty() && !alternate.equals(store.base())) {
                    alternateTried = true;
                    tryAlternateEndpoint(() -> {
                        alternateTried = false;
                        loadSessions(silent, force);
                    });
                    return;
                }
                alternateTried = false;
                // 静默刷新失败时保持现有画面：把错误页反复重绘同样会闪。
                if (silent) return;
                sessions.clear();
                projects.clear();
                pending.clear();
                showListError(result.error);
                return;
            }
            alternateTried = false;
            List<Api.Session> loadedSessions = Api.parseSessions(result.value);
            List<Api.Project> loadedProjects = Api.parseProjects(result.value);
            List<Api.Ask> loadedPending = Api.parsePending(result.value);
            hasMoreProjects = result.value.optBoolean("hasMoreProjects");
            int signature = listSignature(loadedSessions, loadedProjects, loadedPending) + (hasMoreProjects ? 1 : 0);
            // 内容没变就不重建：列表页每 10 秒刷新一次，重建会让正在滑的内容跳动。
            if (silent && !force && !cachedList && signature == lastListSignature) return;
            lastListSignature = signature;
            cachedList = false;
            if (!expandedList) saveSnapshot("recentProjects", result.value);
            sessions.clear();
            sessions.addAll(loadedSessions);
            projects.clear();
            projects.addAll(loadedProjects);
            pending.clear();
            pending.addAll(loadedPending);
            // 只重绘列表页，不再走 showSessionList：那条路径会重新发请求，
            // 与本次回调构成循环，表现为屏幕持续抽动。
            renderSessionListPage();
            recordFirstSync(currentPage);
        });
    }

    /** 列表页内容指纹：会话、项目、待答问题任一变化都要重绘。 */
    private int listSignature(List<Api.Session> sessionList, List<Api.Project> projectList, List<Api.Ask> pendingList) {
        int signature = sessionList.size() * 31 + projectList.size() * 17 + pendingList.size() * 7;
        for (Api.Session session : sessionList) {
            signature = signature * 31 + session.id.hashCode()
                    + (session.running ? 1 : 0) + (session.waiting ? 2 : 0)
                    + session.title.hashCode();
        }
        for (Api.Project project : projectList) {
            signature = signature * 31 + project.project.hashCode() + project.sessions.size()
                    + project.running + project.waiting * 3;
        }
        return signature;
    }

    private int lastListSignature;

    private void showListError(String error) {
        onSessionPage = false;
        WatchUi.Page page = ui.page();
        ui.heading(page, "连不上电脑", "");
        ui.add(page, ui.text(error, 13, WatchUi.DANGER), 0, 12);
        ui.add(page, ui.text("地址：" + store.base(), 11, WatchUi.MUTED), 0, 12);
        ui.add(page, ui.button("重试", true, () -> {
            // 重试前顺手同步一次公网地址：中继重启后公网域名会变，
            // 而错误页是唯一能停留的地方，不在这里同步就永远拿不到新域名。
            syncPublicAddress();
            showSessionList();
        }), 0, 8);

        // 同一台电脑有局域网与公网两个入口，换网络后当前那条可能不通。
        // 给一个显式切换入口，不必重新配对（配对信息是好的，只是路换了）。
        String alternate = store.alternateFor(store.base());
        if (!alternate.isEmpty()) {
            ui.add(page, ui.button("换一个地址", false, () -> {
                tryAlternateEndpoint(this::showSessionList);
            }), 0, 6);
            ui.add(page, ui.text("这台电脑的另一个入口：" + alternate, 10, WatchUi.MUTED), 0, 8);
        }

        ui.add(page, ui.button("打开设置", false, () -> {
            store.clearToken();
            clearActiveBridge();
            showConnect();
        }), 0, 0);
        // 错误页也要能开菜单（右键回到项目列表），否则用户被锁在这一页。
        page.setOnSwipeLeft(() -> showActionMenu(menuForProjects()));
        render(page);
    }

    private final List<Api.Preset> sessionModes = new ArrayList<>();
    private final List<Api.Preset> sessionPermissions = new ArrayList<>();
    private final List<Api.Workspace> sessionWorkspaces = new ArrayList<>();
    private String createMode = "";
    private String createPermission = "";
    private String createWorkspaceId = "";
    private String createWorkspaceName = "";
    private String createWorkspacePath = "";

    /** 新建会话先让用户选好模式和权限，再一次性创建并应用权限。 */
    private void createSession() {
        resetScroll();
        onSessionPage = true;
        editing = true;
        onRemotePage = false;
        onFilePage = false;
        onSubagentPage = false;
        onPlanPage = false;
        sessionModes.clear();
        sessionPermissions.clear();
        sessionWorkspaces.clear();
        createMode = "";
        createPermission = "";
        createWorkspaceId = "";
        createWorkspaceName = "";
        createWorkspacePath = "";
        renderCreateLoading();
        loadCreateOptions();
    }

    private void renderCreateLoading() {
        WatchUi.Page page = ui.page();
        ui.heading(page, "新建会话", "正在读取模式和权限…");
        ui.add(page, ui.text("从电脑获取可选模式和权限", 12, WatchUi.MUTED), 0, 0);
        page.setOnSwipeRight(this::leaveCreateSetup);
        page.setOnSwipeLeft(() -> showActionMenu(menuForProjects()));
        render(page);
    }

    private void loadCreateOptions() {
        final WatchUi.Page loadingPage = currentPage;
        final JSONObject[] catalogs = new JSONObject[2];
        final List<Api.Workspace> workspaces = new ArrayList<>();
        api.get(baseUrl(), "/api/workspaces", store.token(), result -> {
            if (!destroyed && currentPage == loadingPage && result.ok)
                workspaces.addAll(Api.parseWorkspaces(result.value));
        });
        String[] paths = {"/api/modes", "/api/permissions"};
        for (int i = 0; i < paths.length; i++) {
            final int slot = i;
            api.get(baseUrl(), paths[i], store.token(), result -> {
                if (destroyed || currentPage != loadingPage) return;
                if (!result.ok) {
                    renderCreateLoadError((slot == 0 ? "读取模式失败：" : "读取权限失败：") + result.error);
                    return;
                }
                catalogs[slot] = result.value;
                if (catalogs[0] == null || catalogs[1] == null) return;
                sessionModes.addAll(Api.parsePresets(catalogs[0], "presets"));
                sessionPermissions.addAll(Api.parsePresets(catalogs[1], "options"));
                sessionWorkspaces.addAll(workspaces);
                chooseCreateDefaults(catalogs[1]);
                renderCreateSetup();
            });
        }
    }

    private void chooseCreateDefaults(JSONObject permissionValue) {
        createMode = "";
        for (Api.Preset preset : sessionModes) {
            if (preset.broken) continue;
            if (createMode.isEmpty() || preset.isDefault) createMode = preset.id;
            if (preset.isDefault) break;
        }
        createPermission = "";
        String defaultPermission = Api.text(permissionValue, "defaultPreset");
        for (Api.Preset option : sessionPermissions) {
            if (option.id.equals(defaultPermission)) {
                createPermission = option.id;
                break;
            }
        }
        if (createPermission.isEmpty() && !sessionPermissions.isEmpty()) {
            createPermission = sessionPermissions.get(0).id;
        }

        String wantedPath = "";
        if (!currentProject.isEmpty() && !ALL_SESSIONS.equals(currentProject)) {
            for (Api.Project project : projects) {
                if (project.project.equals(currentProject)) {
                    wantedPath = project.path;
                    break;
                }
            }
        }
        if (wantedPath.isEmpty()) {
            for (Api.Session session : sessions) {
                if (session.id.equals(currentSessionId)) {
                    wantedPath = session.projectPath;
                    break;
                }
            }
        }
        if (wantedPath.isEmpty() && !sessions.isEmpty()) wantedPath = sessions.get(0).projectPath;

        Api.Workspace chosen = null;
        for (Api.Workspace workspace : sessionWorkspaces) {
            if (!wantedPath.isEmpty() && wantedPath.equals(workspace.path)) {
                chosen = workspace;
                break;
            }
        }
        if (chosen == null && !currentProject.isEmpty()) {
            for (Api.Workspace workspace : sessionWorkspaces) {
                if (currentProject.equals(workspace.name)) {
                    chosen = workspace;
                    break;
                }
            }
        }
        if (chosen == null) {
            for (Api.Workspace workspace : sessionWorkspaces) {
                if (workspace.sessions > 0) {
                    chosen = workspace;
                    break;
                }
            }
        }
        if (chosen == null && !sessionWorkspaces.isEmpty()) chosen = sessionWorkspaces.get(0);
        if (chosen != null) {
            createWorkspaceId = chosen.id;
            createWorkspaceName = chosen.name;
            createWorkspacePath = chosen.path;
        } else {
            createWorkspacePath = wantedPath;
            if (!currentProject.isEmpty() && !ALL_SESSIONS.equals(currentProject)) {
                createWorkspaceName = currentProject;
            }
        }
    }

    private void renderCreateLoadError(String error) {
        WatchUi.Page page = ui.page();
        ui.heading(page, "新建会话", "");
        ui.add(page, ui.text(error, 12, WatchUi.DANGER), 0, 10);
        ui.add(page, ui.button("重试", true, this::createSession), 0, 7);
        ui.add(page, ui.button("返回", false, this::leaveCreateSetup), 0, 0);
        page.setOnSwipeRight(this::leaveCreateSetup);
        page.setOnSwipeLeft(() -> showActionMenu(menuForProjects()));
        render(page);
    }

    private void renderCreateSetup() {
        resetScroll();
        if (sessionModes.isEmpty() || sessionPermissions.isEmpty()) {
            renderCreateLoadError("电脑端没有提供可用的模式或权限");
            return;
        }
        if (createMode.isEmpty()) {
            for (Api.Preset preset : sessionModes) {
                if (!preset.broken) { createMode = preset.id; break; }
            }
        }
        if (createMode.isEmpty()) {
            renderCreateLoadError("电脑端没有可用模式");
            return;
        }
        if (createPermission.isEmpty()) createPermission = sessionPermissions.get(0).id;
        WatchUi.Page page = ui.page();
        ui.heading(page, "新建会话", createWorkspaceName.isEmpty()
                ? "工作区：电脑端默认" : "工作区：" + clipLine(createWorkspaceName, 12));
        ui.add(page, ui.row("模式", modeDisplayName(createMode) + " · 点一下切换", this::showCreateModePicker), 0, 7);
        ui.add(page, ui.row("权限", permissionDisplayName(createPermission) + " · 点一下修改", this::showCreatePermissionPicker), 0, 7);
        ui.add(page, ui.button("开始创建", true, this::submitCreateSession), 6, 7);
        ui.add(page, ui.button("返回", false, this::leaveCreateSetup), 0, 0);
        page.setOnSwipeRight(this::leaveCreateSetup);
        page.setOnSwipeLeft(() -> showActionMenu(menuForProjects()));
        render(page);
    }

    private void showCreateModePicker() {
        resetScroll();
        if (sessionModes.isEmpty()) return;
        WatchUi.Page page = ui.page();
        ui.heading(page, "选择模式", "新会话使用");
        for (final Api.Preset preset : sessionModes) {
            if (preset.broken) continue;
            String subtitle = preset.description;
            if (preset.id.equals(createMode)) subtitle = "当前 · " + subtitle;
            else if (preset.isDefault) subtitle = "默认 · " + subtitle;
            ui.add(page, ui.row(preset.name, subtitle, () -> {
                createMode = preset.id;
                renderCreateSetup();
            }), 0, 7);
        }
        ui.add(page, ui.button("返回", false, this::renderCreateSetup), 4, 0);
        page.setOnSwipeRight(this::renderCreateSetup);
        page.setOnSwipeLeft(() -> showActionMenu(menuForProjects()));
        render(page);
    }

    private void showCreatePermissionPicker() {
        resetScroll();
        if (sessionPermissions.isEmpty()) return;
        WatchUi.Page page = ui.page();
        ui.heading(page, "选择权限", "新会话使用");
        for (final Api.Preset option : sessionPermissions) {
            String subtitle = option.description;
            if (option.id.equals(createPermission)) subtitle = "当前 · " + subtitle;
            ui.add(page, ui.row(option.name, subtitle, () -> {
                createPermission = option.id;
                renderCreateSetup();
            }), 0, 7);
        }
        ui.add(page, ui.button("返回", false, this::renderCreateSetup), 4, 0);
        page.setOnSwipeRight(this::renderCreateSetup);
        page.setOnSwipeLeft(() -> showActionMenu(menuForProjects()));
        render(page);
    }

    private void submitCreateSession() {
        if (createMode.isEmpty()) {
            renderCreateLoadError("电脑端没有可用模式");
            return;
        }
        JSONObject body = new JSONObject();
        try {
            if (!createMode.isEmpty()) body.put("agentPreset", createMode);
            if (!createPermission.isEmpty()) body.put("permissionPreset", createPermission);
            if (!createWorkspaceId.isEmpty()) body.put("workspaceId", createWorkspaceId);
            if (!createWorkspacePath.isEmpty()) body.put("projectPath", createWorkspacePath);
        } catch (Exception ignored) {
            // 字符串不会失败。
        }
        WatchUi.Page page = ui.page();
        ui.heading(page, "新建会话", "正在创建…");
        ui.add(page, ui.text(modeDisplayName(createMode) + " · " + permissionDisplayName(createPermission),
                12, WatchUi.MUTED), 0, 0);
        page.setOnSwipeRight(this::leaveCreateSetup);
        page.setOnSwipeLeft(() -> showActionMenu(menuForProjects()));
        render(page);
        final WatchUi.Page submittingPage = page;
        api.post(baseUrl(), "/api/create", store.token(), body, result -> {
            if (destroyed || currentPage != submittingPage) return;
            if (!result.ok) {
                renderCreateError(result.error);
                return;
            }
            String sessionId = Api.text(result.value, "sessionId");
            if (sessionId.isEmpty()) {
                renderCreateError("电脑端没有返回会话 id");
                return;
            }
            String warning = Api.text(result.value, "warning");
            if (!warning.isEmpty()) showToast(warning);
            Api.Session session = newSession(sessionId);
            session.project = createWorkspaceName;
            session.projectPath = createWorkspacePath;
            sessions.add(0, session);
            showSession(sessionId);
        });
    }

    private void renderCreateError(String error) {
        WatchUi.Page page = ui.page();
        ui.heading(page, "新建失败", "");
        ui.add(page, ui.text(error, 13, WatchUi.DANGER), 0, 12);
        ui.add(page, ui.button("重试", true, this::submitCreateSession), 0, 7);
        ui.add(page, ui.button("返回", false, this::renderCreateSetup), 0, 0);
        page.setOnSwipeRight(this::renderCreateSetup);
        page.setOnSwipeLeft(() -> showActionMenu(menuForProjects()));
        render(page);
    }

    private void leaveCreateSetup() {
        editing = false;
        onSessionPage = false;
        refresh.removeCallbacks(sessionTicker);
        showSessionList();
    }

    private String modeDisplayName(String id) {
        for (Api.Preset preset : sessionModes) {
            if (preset.id.equals(id)) return preset.name;
        }
        return RemoteBridge.modeName(id);
    }

    private String permissionDisplayName(String id) {
        for (Api.Preset option : sessionPermissions) {
            if (option.id.equals(id)) return option.name;
        }
        String name = RemoteBridge.permissionName(id);
        return name.isEmpty() ? id : name;
    }

    /** 从会话菜单进入的模式/权限页统一用同样的手势回会话或开菜单。 */
    private void bindSessionOptionSwipe(WatchUi.Page page) {
        page.setOnSwipeRight(this::returnToSessionFromOptions);
        page.setOnSwipeLeft(() -> showActionMenu(menuForSession()));
    }

    private void returnToSessionFromOptions() {
        if (currentSessionId.isEmpty()) {
            editing = false;
            onSessionPage = false;
            showSessionList();
            return;
        }
        editing = false;
        onSessionPage = true;
        renderSession("");
        loadSession(currentSessionId, false);
    }

    private void showSessionModePicker() {
        if (currentSessionId.isEmpty()) {
            showToast("还没有打开会话");
            return;
        }
        onSessionPage = true;
        editing = true;
        WatchUi.Page page = ui.page();
        ui.heading(page, "会话模式", "正在读取…");
        ui.add(page, ui.text("从电脑获取可选模式", 12, WatchUi.MUTED), 0, 0);
        bindSessionOptionSwipe(page);
        render(page);
        final WatchUi.Page loadingPage = page;
        api.get(baseUrl(), "/api/modes", store.token(), result -> {
            if (destroyed || currentPage != loadingPage) return;
            if (!result.ok) {
                renderSessionOptionError("读取模式失败：" + result.error);
                return;
            }
            sessionModes.clear();
            sessionModes.addAll(Api.parsePresets(result.value, "presets"));
            renderSessionModePicker();
        });
    }

    private void renderSessionModePicker() {
        WatchUi.Page page = ui.page();
        ui.heading(page, "会话模式", "当前：" + modeDisplayName(currentAgentPreset));
        ui.add(page, ui.text(currentAgentPresetSelectable ? "开始对话前可以切换" : "已经开始对话，模式已固定",
                10, WatchUi.MUTED), 0, 8);
        for (final Api.Preset preset : sessionModes) {
            if (preset.broken) continue;
            String subtitle = preset.description;
            if (preset.id.equals(currentAgentPreset)) subtitle = "当前 · " + subtitle;
            else if (!currentAgentPresetSelectable) subtitle = "已固定 · " + subtitle;
            ui.add(page, ui.row(preset.name, subtitle, () -> applySessionMode(preset.id)), 0, 7);
        }
        ui.add(page, ui.button("返回会话", false, this::returnToSessionFromOptions), 4, 0);
        bindSessionOptionSwipe(page);
        render(page);
    }

    private void applySessionMode(String preset) {
        if (!currentAgentPresetSelectable) {
            showToast("已经开始对话，模式已固定");
            return;
        }
        if (preset.equals(currentAgentPreset)) {
            returnToSessionFromOptions();
            return;
        }
        JSONObject body = new JSONObject();
        try {
            body.put("id", currentSessionId);
            body.put("preset", preset);
        } catch (Exception ignored) {
            // 字符串不会失败。
        }
        WatchUi.Page page = ui.page();
        ui.heading(page, "会话模式", "正在切换…");
        ui.add(page, ui.text(modeDisplayName(preset), 12, WatchUi.MUTED), 0, 0);
        bindSessionOptionSwipe(page);
        render(page);
        final WatchUi.Page switchingPage = page;
        api.post(baseUrl(), "/api/session/mode", store.token(), body, result -> {
            if (destroyed || currentPage != switchingPage) return;
            if (!result.ok) {
                editing = false;
                renderSession("切换模式失败：" + result.error);
                return;
            }
            String committed = Api.text(result.value, "preset");
            if (!committed.isEmpty()) currentAgentPreset = committed;
            editing = false;
            renderSession("已切换到 " + modeDisplayName(currentAgentPreset));
            loadSession(currentSessionId, false);
        });
    }

    private void showSessionPermissionPicker() {
        if (currentSessionId.isEmpty()) {
            showToast("还没有打开会话");
            return;
        }
        onSessionPage = true;
        editing = true;
        WatchUi.Page page = ui.page();
        ui.heading(page, "会话权限", "正在读取…");
        ui.add(page, ui.text("从电脑获取可选权限", 12, WatchUi.MUTED), 0, 0);
        bindSessionOptionSwipe(page);
        render(page);
        final WatchUi.Page loadingPage = page;
        api.get(baseUrl(), "/api/permissions", store.token(), result -> {
            if (destroyed || currentPage != loadingPage) return;
            if (!result.ok) {
                renderSessionOptionError("读取权限失败：" + result.error);
                return;
            }
            sessionPermissions.clear();
            sessionPermissions.addAll(Api.parsePresets(result.value, "options"));
            renderSessionPermissionPicker();
        });
    }

    private void renderSessionPermissionPicker() {
        WatchUi.Page page = ui.page();
        ui.heading(page, "会话权限", "当前：" + permissionDisplayName(currentPermissionPreset));
        for (final Api.Preset option : sessionPermissions) {
            String subtitle = option.description;
            if (option.id.equals(currentPermissionPreset)) subtitle = "当前 · " + subtitle;
            ui.add(page, ui.row(option.name, subtitle, () -> applySessionPermission(option.id)), 0, 7);
        }
        ui.add(page, ui.button("返回会话", false, this::returnToSessionFromOptions), 4, 0);
        bindSessionOptionSwipe(page);
        render(page);
    }

    private void applySessionPermission(String preset) {
        if (preset.equals(currentPermissionPreset)) {
            returnToSessionFromOptions();
            return;
        }
        JSONObject body = new JSONObject();
        try {
            body.put("id", currentSessionId);
            body.put("preset", preset);
        } catch (Exception ignored) {
            // 字符串不会失败。
        }
        WatchUi.Page page = ui.page();
        ui.heading(page, "会话权限", "正在修改…");
        ui.add(page, ui.text(permissionDisplayName(preset), 12, WatchUi.MUTED), 0, 0);
        bindSessionOptionSwipe(page);
        render(page);
        final WatchUi.Page switchingPage = page;
        api.post(baseUrl(), "/api/session/permission", store.token(), body, result -> {
            if (destroyed || currentPage != switchingPage) return;
            if (!result.ok) {
                editing = false;
                renderSession("修改权限失败：" + result.error);
                return;
            }
            String applied = Api.text(result.value, "preset");
            currentPermissionPreset = applied.isEmpty() ? preset : applied;
            editing = false;
            renderSession("权限已改为 " + permissionDisplayName(currentPermissionPreset));
            loadSession(currentSessionId, false);
        });
    }

    private void renderSessionOptionError(String error) {
        WatchUi.Page page = ui.page();
        ui.heading(page, "会话设置", "");
        ui.add(page, ui.text(error, 12, WatchUi.DANGER), 0, 10);
        ui.add(page, ui.button("返回会话", true, this::returnToSessionFromOptions), 0, 0);
        bindSessionOptionSwipe(page);
        render(page);
    }

    private Api.Session newSession(String sessionId) {
        Api.Session session = new Api.Session();
        session.id = sessionId;
        session.title = "新会话";
        session.updatedAt = System.currentTimeMillis();
        return session;
    }

    // -------------------------------------------------------------- 会话页

    private void showSession(String sessionId) {
        currentParent = currentChildMode = "";
        if (!sessionId.equals(currentSessionId)) {
            openRows.clear();
            openGroups.clear();
            sessionGeneration++;
            sessionRequestId = "";
            refreshQueued = refreshRequired = false;
        }
        lastContentSignature = 0;
        currentRunning = false;
        for (Api.Session item : sessions) {
            if (sessionId.equals(item.id)) { currentRunning = item.running; break; }
        }
        currentHasMore = false;
        currentQueue.clear();
        currentSessionId = sessionId;
        currentSessionTitle = titleOf(sessionId);
        usage = null;
        sessionFiles.clear();
        currentAgentPreset = "";
        currentAgentPresetSelectable = false;
        currentPermissionPreset = "";
        store.setLastSession(sessionId, currentSessionTitle);
        onSessionPage = true;
        onRemotePage = false;
        editing = false;
        // 从项目列表正常进入时，返回目标是列表；子任务入口会在本方法返回后覆盖它。
        sessionReturnTo = "";
        messages.clear();
        steps.clear();
        currentAsk = null;
        // 进入会话时自动滚到最新内容，省去手动翻到底部。
        autoScrollToBottom = true;
        JSONObject previous = snapshot("page");
        cachedPage = previous != null && sessionId.equals(previous.optString("id"));
        if (cachedPage) {
            currentSessionTitle = previous.optString("title", currentSessionTitle);
            currentParent = previous.optString("parentId");
            currentChildMode = previous.optString("subagentMode");
            currentRunning = previous.optBoolean("running");
            if (!previous.has("messages")) {
                try { previous.put("messages", previous.optJSONArray("steps")); } catch (Exception ignored) { }
            }
            messages.addAll(Api.parseMessages(previous));
            steps.addAll(Api.parseSteps(previous));
            usage = Api.parseUsage(previous);
            if (remoteBridge != null) remoteBridge.restoreSession(previous);
        }
        loadSession(sessionId, false);
        renderSession(cachedPage ? "上次内容 · 等待同步" : "正在载入…");
        refresh.removeCallbacks(sessionTicker);
        refresh.postDelayed(sessionTicker, SESSION_REFRESH_MS);
    }

    private String titleOf(String sessionId) {
        for (Api.Session session : sessions) {
            if (session.id.equals(sessionId)) return session.title;
        }
        return "会话";
    }

    private void loadSession(String sessionId, boolean silent) {
        loadSession(sessionId, silent, false);
    }

    private void loadSession(String sessionId, boolean silent, boolean live) {
        if (!store.paired() || sessionId.isEmpty()) return;
        if (remoteBridge != null) remoteBridge.feed.select(sessionId);
        if (sessionId.equals(sessionRequestId)) {
            refreshQueued = true;
            refreshRequired |= !silent;
            return;
        }
        int generation = ++sessionGeneration;
        sessionRequestId = sessionId;
        RemoteBridge source = remoteBridge;
        api.get(baseUrl(), "/api/session?id=" + Api.urlEncode(sessionId) + (live ? "&live=1" : ""), store.token(), result -> {
            if (source != remoteBridge) return;
            if (generation != sessionGeneration) return;
            sessionRequestId = "";
            if (refreshQueued) {
                boolean required = refreshRequired;
                refreshQueued = refreshRequired = false;
                if (required && !destroyed && onSessionPage && !editing && sessionId.equals(currentSessionId)) {
                    loadSession(sessionId, false);
                    return;
                }
                refresh.post(() -> {
                    if (!destroyed && onSessionPage && !editing && sessionId.equals(currentSessionId)
                            && sessionRequestId.isEmpty()) loadSession(sessionId, true, true);
                });
            }
            if (destroyed || !onSessionPage || !sessionId.equals(currentSessionId)) return;
            // 请求在途时用户可能已经进入输入页；此时绝不能重建整屏。
            if (editing) return;
            if (!result.ok) {
                if (cachedPage) {
                    if (!silent) showToast("同步失败，正在自动重试");
                    return;
                }
                if (result.error != null && result.error.contains("RATE_LIMITED")) {
                    if (silent) return;
                    renderSessionError("电脑端请求太频繁，请稍后重试");
                    return;
                }
                if (!silent) renderSessionError(result.error);
                return;
            }
            List<Api.Message> loaded = Api.parseMessages(result.value);
            List<Api.Step> loadedSteps = Api.parseSteps(result.value);
            Api.Usage loadedUsage = Api.parseUsage(result.value);
            boolean wasRunning = currentRunning;
            currentRunning = result.value.optBoolean("running", false);
            if (source != null) currentRunning = source.feed.running(sessionId, currentRunning);
            currentParent = result.value.optString("parentId");
            currentChildMode = result.value.optString("subagentMode");
            boolean pendingState = result.value.optBoolean("statePending");
            if (renderedRunning && !currentRunning) collapseProcess();
            if (pendingState) loadedUsage = usage;
            else {
                currentAgentPreset = Api.text(result.value, "agentPreset");
                currentAgentPresetSelectable = result.value.optBoolean("agentPresetSelectable", false);
                currentPermissionPreset = Api.text(result.value, "permissionPreset");
                currentAsk = Api.parseQuestion(result.value.optJSONObject("question"), sessionId, currentSessionTitle);
                currentQueue.clear();
                currentQueue.addAll(Api.parseQueue(result.value));
            }
            currentBeforeSeq = result.value.optLong("beforeSeq", 0L);
            currentHasMore = result.value.optBoolean("hasMore", false);
            String title = result.value.optString("title", "");
            if (!title.isEmpty()) currentSessionTitle = title;

            // 会话里出现过的文件：文件页用它列表，也是中继允许读取的白名单来源。
            sessionFiles.clear();
            JSONArray fileArray = result.value.optJSONArray("files");
            if (fileArray != null) {
                for (int i = 0; i < fileArray.length(); i++) {
                    Api.FileEntry entry = Api.FileEntry.from(fileArray.optJSONObject(i));
                    if (entry != null) sessionFiles.add(entry);
                }
            }

            // 只在内容真的变了才更新。
            //
            // 这里曾经写成「静默刷新时只要状态不是运行中就重建」，结果空闲会话每 4 秒
            // 整屏重建一次，屏幕上就是持续闪烁。现在改成只替换列表区。
            int signature = contentSignature(loaded, loadedSteps, loadedUsage);
            if (silent && !cachedPage && contentArea != null && signature == lastContentSignature
                    && (usage == null) == (loadedUsage == null)
                    && renderedRunning == currentRunning && renderedQuestion == (currentAsk != null)) return;
            boolean replacePreview = cachedPage || contentArea == null;
            boolean refreshActions = wasRunning != currentRunning || currentRunning != renderedRunning
                    || (currentAsk != null) != renderedQuestion;
            cachedPage = false;
            if (!pendingState) saveSnapshot("page", result.value);
            lastContentSignature = signature;
            messages.clear();
            messages.addAll(loaded);
            steps.clear();
            steps.addAll(loadedSteps);
            usage = loadedUsage;
            if (silent && !replacePreview && !refreshActions) {
                // 自动刷新：原位更新列表，但副标题（模型/上下文）也要跟着变。
                refreshSessionContent();
                updateHeading();
            } else {
                if (replacePreview) autoScrollToBottom = true;
                renderSession("");
            }
            recordFirstSync(currentPage);
        });
    }

    /** 只更新标题与副标题，不动列表区。 */
    private void updateHeading() {
        View root = getWindow().getDecorView().findViewById(android.R.id.content);
        if (!(root instanceof android.view.ViewGroup)) return;
        android.view.ViewGroup group = (android.view.ViewGroup) root;
        for (int i = 0; i < group.getChildCount(); i++) {
            View child = group.getChildAt(i);
            if (!(child instanceof android.view.ViewGroup)) continue;
            android.view.ViewGroup frame = (android.view.ViewGroup) child;
            for (int j = 0; j < frame.getChildCount(); j++) {
                View inner = frame.getChildAt(j);
                if (!(inner instanceof android.widget.ScrollView)) continue;
                android.view.ViewGroup content = (android.view.ViewGroup) ((android.widget.ScrollView) inner).getChildAt(0);
                // 标题区的前两个子视图是标题与副标题。
                for (int k = 0; k < Math.min(2, content.getChildCount()); k++) {
                    View view = content.getChildAt(k);
                    if (view instanceof TextView) {
                        TextView text = (TextView) view;
                        if (k == 0) text.setText(clipLine(currentSessionTitle, 14));
                        else text.setText(sessionSubtitle());
                    }
                }
                return;
            }
        }
    }

    /** 画面内容指纹：消息、步骤、用量、运行状态、提问，任一变化都要重绘。 */
    private int contentSignature(List<Api.Message> messageList, List<Api.Step> stepList, Api.Usage usageValue) {
        int signature = 17;
        signature = signature * 31 + messageList.size();
        for (Api.Message message : messageList) {
            signature = signature * 31 + message.text.hashCode() + message.tools.size() + message.files.hashCode();
        }
        signature = signature * 31 + stepList.size();
        for (Api.Step step : stepList) {
            signature = signature * 31 + step.status.hashCode() + step.result.hashCode()
                    + step.name.hashCode() + step.detail.hashCode() + step.thinking.hashCode()
                    + step.files.hashCode() + step.text.hashCode() + (int) step.seq;
        }
        signature = signature * 31 + (currentRunning ? 1 : 0);
        signature = signature * 31 + (currentAsk == null ? 0 : 7);
        if (usageValue != null) {
            // 用 int 截断即可：指纹只用来判断「是否变化」，不需要完整数值。
            signature = signature * 31 + (int) (usageValue.outputTokens + usageValue.pressureTokens);
        }
        return signature;
    }

    private void renderSessionError(String error) {
        contentArea = null;
        WatchUi.Page page = ui.page();
        ui.heading(page, "读取失败", currentSessionTitle);
        ui.add(page, ui.text(error, 13, WatchUi.DANGER), 0, 12);
        ui.add(page, ui.text("地址：" + store.base(), 11, WatchUi.MUTED), 0, 12);
        ui.add(page, ui.button("重试", true, () -> loadSession(currentSessionId, false)), 0, 8);
        // 必须留出口：应用会直接恢复到上次的会话页，若只给「重试」，地址失效时
        // （换网、中继换机或换端口）就再也进不了设置页，只能卸载重装。
        ui.add(page, ui.button("重新配对", false, () -> {
            store.clearToken();
            clearActiveBridge();
            showConnect();
        }), 0, 0);
        // 手势与正常会话页保持一致，否则左滑开不了菜单、右滑回不去列表。
        page.setOnSwipeRight(this::backToList);
        page.setOnSwipeLeft(() -> showActionMenu(menuForSession()));
        render(page);
    }

    /** 重建会话页。hint 非空时在消息区顶部显示提示文字。 */
    private boolean renderedRunning, renderedQuestion;

    private void renderSession(String hint) {
        renderedRunning = currentRunning;
        renderedQuestion = currentAsk != null;
        WatchUi.Page page = ui.page();
        contentArea = null;
        // 标题限制在一行内：圆屏的可视高度有限，长标题折行会把内容挤出屏幕。
        ui.heading(page, clipLine(currentSessionTitle, 14), sessionSubtitle());

        if (!hint.isEmpty()) {
            ui.add(page, ui.text(hint, 12, WatchUi.MUTED), 0, 8);
        }

        // 操作按钮放在内容上方：长对话里用户不必先滚到底部才能发消息。
        if (currentAsk != null) {
            LinearLayout ask = ui.card();
            ask.addView(ui.text("AI 在等你回答", 13, WatchUi.WARN));
            String preview = currentAsk.questions.isEmpty() ? "" : currentAsk.questions.get(0).question;
            if (!preview.isEmpty()) {
                TextView sub = ui.text(cut(preview, 60), 11, WatchUi.MUTED);
                sub.setPadding(0, ui.dp(5), 0, 0);
                ask.addView(sub);
            }
            ask.setOnClickListener(v -> showQuestion(currentAsk));
            ask.setFocusable(true);
            ask.setClickable(true);
            ui.add(page, ask, 0, 8);
        }

        // 操作入口收敛：左滑打开菜单能拿到全部功能，页面上只保留最常用的两个，
        // 把屏幕留给内容（之前两排按钮占掉了近一半高度）。
        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.addView(ui.button("发消息", true, this::showCompose), weighted(0));
        View second = currentRunning
                ? ui.button("停止", false, this::cancelRun)
                : (currentAsk != null ? ui.button("回答", false, () -> showQuestion(currentAsk)) : ui.button("刷新", false, () -> {
                    renderSession("正在刷新…");
                    loadSession(currentSessionId, false);
                }));
        actions.addView(second, weighted(0));
        ui.add(page, actions, 0, 7);

        // 步骤区放在一个独立容器里：内容变化时可以只换它，不必重建整屏。
        // 整屏重建会让正在看的内容跳动，这是闪烁与卡顿感的来源。
        contentArea = new LinearLayout(this);
        contentArea.setOrientation(LinearLayout.VERTICAL);
        // 至少占满一屏：否则内容少的时候整页没法滚动，多点几下也翻不动。
        contentArea.setMinimumHeight(getResources().getDisplayMetrics().heightPixels);
        ui.add(page, contentArea, 0, 0);
        fillContent();

        // 历史翻页：手表只拉最近一批，想往前看要点一下。
        if (currentHasMore) {
            ui.add(page, ui.button("看更早的内容", false, this::loadOlder), 4, 7);
        }
        ui.add(page, ui.text("右滑返回 · 左滑菜单", 9, WatchUi.MUTED), 6, 0);

        // 手势：右滑返回上一级，左滑打开操作菜单。
        page.setOnSwipeRight(this::backToList);
        page.setOnSwipeLeft(() -> showActionMenu(menuForSession()));
        // 进入会话时直接看到最新内容；手动刷新或翻页时不打断当前位置。
        if (autoScrollToBottom) {
            autoScrollToBottom = false;
            scrollToBottomAfterRender();
        }
        render(page);
    }

    /** 下一次重建会话页时是否自动滚到末尾。 */
    private boolean autoScrollToBottom;

    /**
     * 排队消息页：列出还没发出的消息，可逐条删除或「立即发送」。
     *
     * 数据来自会话投影的 inbox（next-step 是插话、next-turn 是下一轮），
     * 每次操作后用 session/updateQueue 按 itemId 处理那一条。
     */
    private void showQueue() {
        onSessionPage = false;
        WatchUi.Page page = ui.page();
        ui.heading(page, "排队消息", currentSessionTitle);
        final LinearLayout list = ui.card();
        ui.add(page, list, 0, 8);
        renderQueuePage(page, list);
    }

    /** 用当前会话数据里的队列渲染这一页。 */
    private void renderQueuePage(WatchUi.Page page, LinearLayout list) {
        list.removeAllViews();
        if (currentQueue.isEmpty()) {
            list.addView(ui.text("没有排队中的消息", 11, WatchUi.MUTED));
            ui.add(page, ui.button("返回会话", true, () -> showSession(currentSessionId)), 0, 8);
            render(page);
            return;
        }
        list.addView(ui.text("共 " + currentQueue.size() + " 条", 11, WatchUi.ACCENT));
        for (int i = 0; i < currentQueue.size(); i++) {
            final Api.QueuedMessage item = currentQueue.get(i);
            String shown = item.text.trim().isEmpty() ? "（空消息）" : clipLine(item.text, 18);
            ui.add(page, ui.row(shown, "点一下：立即发送这条",
                    () -> queueAction(item, "steer")), 0, 6);
            ui.add(page, ui.row("删除这条", "不再发送", () -> queueAction(item, "remove")), 0, 4);
        }
        ui.add(page, ui.button("返回会话", true, () -> showSession(currentSessionId)), 0, 8);
        render(page);
    }

    /** 对一条排队消息执行 remove / steer。 */
    private void queueAction(Api.QueuedMessage item, String kind) {
        JSONObject body = new JSONObject();
        try {
            body.put("id", currentSessionId);
            body.put("itemId", item.id);
            body.put("kind", kind);
        } catch (Exception ignored) { }
        api.post(baseUrl(), "/api/session/queue", store.token(), body, result -> {
            if (destroyed) return;
            if (!result.ok) {
                showToast("操作失败：" + result.error);
                return;
            }
            showToast("steer".equals(kind) ? "已要求立即发送" : "已删除");
            loadSession(currentSessionId, false);
            showQueue();
        });
    }

    /** 当前会话排队中的消息（每次会话刷新后更新）。 */
    private final List<Api.QueuedMessage> currentQueue = new ArrayList<>();

    // -------------------------------------------------------------- 终端

    /** 当前终端 id；空表示还没创建。 */
    private String terminalId = "";
    /** 已读到的输出序号。 */
    private int terminalSince;
    /** 终端屏幕缓冲（已剥掉 ANSI 转义）。 */
    private final StringBuilder terminalScreen = new StringBuilder();
    private TextView terminalView;
    private boolean terminalPolling;

    /**
     * 手表上的精简终端：显示输出 + 输入命令。
     *
     * 手表屏幕只有三百多像素高，做完整终端模拟没有意义；这里只保留
     * 「看输出、敲命令」两件事，输出靠 HTTP 轮询增量拉取。
     */
    private void showTerminal() {
        onSessionPage = false;
        WatchUi.Page page = ui.page();
        ui.heading(page, "终端", currentSessionTitle);

        final EditText command = new EditText(this);
        command.setHint("输入命令，如 ls");
        command.setTextSize(12);
        command.setTextColor(WatchUi.FG);
        command.setHintTextColor(WatchUi.MUTED);
        command.setSingleLine(true);
        command.setBackground(ui.surface(WatchUi.SURFACE, 14));
        command.setPadding(ui.dp(10), ui.dp(8), ui.dp(10), ui.dp(8));
        ui.add(page, command, 0, 8);

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.addView(ui.button("发送", true, () -> {
            String text = command.getText().toString();
            if (text.trim().isEmpty()) return;
            command.setText("");
            terminalInput(text + "\n");
        }), weighted(0));
        actions.addView(ui.button("Ctrl+C", false, () -> terminalInput("\u0003")), weighted(0));
        ui.add(page, actions, 0, 6);

        terminalView = ui.text(terminalScreen.length() == 0 ? "（还没有输出）" : terminalScreen.toString(),
                10, WatchUi.FG);
        terminalView.setTypeface(android.graphics.Typeface.MONOSPACE);
        LinearLayout screen = ui.card();
        screen.addView(terminalView);
        ui.add(page, screen, 0, 8);

        ui.add(page, ui.button("返回会话", false, () -> showSession(currentSessionId)), 0, 0);
        render(page);

        if (terminalId.isEmpty()) createTerminal();
        else pollTerminal();
    }

    private void createTerminal() {
        JSONObject body = new JSONObject();
        try {
            body.put("action", "create");
            body.put("id", currentSessionId);
            // 圆屏可视宽度约 320px，按等宽字符约 24 列起步。
            body.put("cols", 40);
            body.put("rows", 20);
        } catch (Exception ignored) { }
        api.post(baseUrl(), "/api/terminal", store.token(), body, result -> {
            if (destroyed) return;
            if (!result.ok) {
                showToast("创建终端失败：" + result.error);
                return;
            }
            JSONObject terminal = result.value.optJSONObject("terminal");
            terminalId = terminal == null ? "" : Api.text(terminal, "id");
            terminalSince = 0;
            terminalScreen.setLength(0);
            if (terminalId.isEmpty()) {
                showToast("创建终端失败：没有返回 id");
                return;
            }
            pollTerminal();
        });
    }

    private void terminalInput(String data) {
        if (terminalId.isEmpty()) {
            showToast("终端还没准备好");
            return;
        }
        JSONObject body = new JSONObject();
        try {
            body.put("action", "input");
            body.put("terminalId", terminalId);
            body.put("data", data);
        } catch (Exception ignored) { }
        api.post(baseUrl(), "/api/terminal", store.token(), body, result -> {
            if (destroyed) return;
            if (!result.ok) showToast(result.error);
            else pollTerminal();
        });
    }

    private void pollTerminal() {
        if (terminalPolling || terminalId.isEmpty() || destroyed) return;
        terminalPolling = true;
        api.get(baseUrl(), "/api/terminal/output?id=" + Api.urlEncode(terminalId)
                + "&since=" + terminalSince, store.token(), result -> {
            terminalPolling = false;
            if (destroyed || !result.ok) return;
            int next = result.value.optInt("next", terminalSince);
            JSONArray frames = result.value.optJSONArray("frames");
            if (frames != null && frames.length() > 0) {
                for (int i = 0; i < frames.length(); i++) {
                    JSONObject frame = frames.optJSONObject(i);
                    if (frame == null) continue;
                    String kind = Api.text(frame, "kind");
                    String data = Api.text(frame, "data");
                    if ("reset".equals(kind)) terminalScreen.setLength(0);
                    terminalScreen.append(cleanAnsi(data));
                }
                // 只保留最后 4000 字符：手表显示不了更多，留着只会越来越慢。
                if (terminalScreen.length() > 4000) {
                    terminalScreen.delete(0, terminalScreen.length() - 4000);
                }
                if (terminalView != null) terminalView.setText(terminalScreen.toString());
            }
            terminalSince = next;
            // 300ms 拉一次增量，与手机端保持一致。
            postDelayed(this::pollTerminal, 300);
        });
    }

    /** 剥掉 ANSI 转义序列，手表上不需要颜色。 */
    private static String cleanAnsi(String text) {
        if (text == null) return "";
        return text.replaceAll("\u001b\\[[0-9;?]*[a-zA-Z]", "")
                .replaceAll("\u001b\\][^\u0007]*\u0007", "")
                .replaceAll("\r", "");
    }

    /** 菜单项：标题、说明与动作。 */
    static final class MenuItem {
        final String title;
        final String subtitle;
        final Runnable action;

        MenuItem(String title, String subtitle, Runnable action) {
            this.title = title;
            this.subtitle = subtitle;
            this.action = action;
        }
    }

    /** 会话页的操作菜单。 */
    private List<MenuItem> menuForSession() {
        List<MenuItem> items = new ArrayList<>();
        items.add(new MenuItem("发消息", "给这个会话发一条", this::showCompose));
        items.add(new MenuItem("电脑文档", "浏览磁盘和最近阅读", this::openDocuments));
        if (currentRunning) {
            items.add(new MenuItem("停止生成", "让 AI 立即停下", this::cancelRun));
            items.add(new MenuItem("排队消息", "查看 / 清空还没发出的消息", this::showQueue));
        }
        if (currentAsk != null) {
            items.add(new MenuItem("回答问题", "AI 正在等你", () -> showQuestion(currentAsk)));
        }
        items.add(new MenuItem(showAllSteps ? "只看对话" : "看全部步骤",
                showAllSteps ? "隐藏工具调用细节" : "显示每一步工具与结果", () -> {
            showAllSteps = !showAllSteps;
            resetScroll();
            renderSession("");
        }));
        items.add(new MenuItem("刷新", "重新拉取最新内容", () -> {
            renderSession("正在刷新…");
            loadSession(currentSessionId, false);
        }));
        items.add(new MenuItem("时间线", "任务进度与时间脉络", this::showTimeline));
        items.add(new MenuItem("上下文", "占用、历史与文件", this::showContext));
        items.add(new MenuItem("用量", "Token 与耗时", this::showUsage));
        items.add(new MenuItem("模型", "切换模型与推理强度", this::showModelPicker));
        String modeSubtitle;
        if (currentAgentPreset.isEmpty()) {
            modeSubtitle = "选择标准模式、聊天模式等";
        } else {
            modeSubtitle = "当前：" + modeDisplayName(currentAgentPreset)
                    + (currentAgentPresetSelectable ? " · 可切换" : " · 已固定");
        }
        items.add(new MenuItem("模式", modeSubtitle, this::showSessionModePicker));
        String permissionSubtitle = currentPermissionPreset.isEmpty()
                ? "修改当前会话的权限"
                : "当前：" + permissionDisplayName(currentPermissionPreset);
        items.add(new MenuItem("权限", permissionSubtitle, this::showSessionPermissionPicker));
        // 子任务与计划的入口**始终显示**：数据要等会话响应回来才有，按有无决定是否
        // 显示会让入口在数据到达前消失；点进去空列表也给了明确说明。
        items.add(new MenuItem("子任务", "这个会话派生的子智能体", this::openSubagentPage));
        items.add(new MenuItem("计划与任务", "待办、团队任务与目标", this::showPlan));
        // 文件列表要等会话数据回来才有，所以入口**始终显示**：点进去再按需拉取。
        // 之前按 sessionFiles 是否为空来决定显示，而菜单在会话数据回来之前就建好了，
        // 结果入口根本不出现（点了也永远看不到文件）。
        items.add(new MenuItem("查看文件", "会话里出现的 md / 代码文件", this::showFileList));
        items.add(new MenuItem("终端", "在这个会话的目录里执行命令", this::showTerminal));
        if (currentHasMore) {
            items.add(new MenuItem("看更早的内容", "往前翻历史", this::loadOlder));
        }
        items.add(new MenuItem("跳到最新", "滚到对话末尾", () -> {
            scrollToBottomAfterRender();
            renderSession("");
        }));
        items.add(new MenuItem("设置", "连接地址与配对", this::showConnect));
        items.add(new MenuItem("subagents".equals(sessionReturnTo) ? "返回子任务" : "返回列表",
                "回到上一级列表", this::backToList));
        return items;
    }

    /** 项目列表页的操作菜单。 */
    private List<MenuItem> menuForProjects() {
        List<MenuItem> items = new ArrayList<>();
        items.add(new MenuItem("电脑文档", "浏览磁盘和最近阅读", this::openDocuments));
        items.add(new MenuItem("新建会话", "在这台电脑上开一个新会话", this::createSession));
        // 分类方式：三种视图都在这一个入口里循环切换，选中后记住偏好。
        String mode = store.listMode();
        String current = "workspace".equals(mode) ? "按工作区" : ("time".equals(mode) ? "按时间" : "按进行状态");
        items.add(new MenuItem("分类方式", "当前：" + current + "（点一下换一种）", this::cycleListMode));
        items.add(new MenuItem("全部会话", "不分组，看所有会话", () -> {
            expandedList = true;
            currentProject = ALL_SESSIONS;
            resetScroll();
            showSessionList();
        }));
        if (!currentProject.isEmpty() && !ALL_SESSIONS.equals(currentProject)) {
            items.add(new MenuItem("返回分组", "回到分组列表", () -> {
                currentProject = "";
                resetScroll();
                showSessionList();
            }));
        }
        items.add(new MenuItem("刷新", "重新拉取列表", () -> {
            showSessionList();
        }));
        items.add(new MenuItem("设置", "连接地址与配对", this::showConnect));
        items.add(new MenuItem("断开连接", "清除配对，重新配一次", this::disconnect));
        return items;
    }

    private Documents documents;

    private void openDocuments() {
        openDocuments("");
    }

    private void openLink(String path) {
        if (FileLinks.web(path)) {
            try {
                startActivity(new Intent(Intent.ACTION_VIEW, android.net.Uri.parse(path))
                        .addCategory(Intent.CATEGORY_BROWSABLE));
            } catch (android.content.ActivityNotFoundException | SecurityException e) {
                showToast("手表上没有可用的浏览器");
            }
        } else if (!path.isEmpty()) openDocuments(path);
    }

    private void openDocuments(String path) {
        boolean fromSession = onSessionPage;
        boolean restoreEditing = editing;
        WatchUi.Page origin = currentPage;
        int scroll = currentScroll();
        String session = fromSession ? currentSessionId : sessions.isEmpty() ? "" : sessions.get(0).id;
        onSessionPage = onRemotePage = onSubagentPage = onPlanPage = false;
        onFilePage = editing = true;
        documents = new Documents(this, ui, api, snapshotScope(), session, page -> {
            resetScroll();
            render(page);
        }, () -> {
            documents = null;
            onFilePage = editing = false;
            resetScroll();
            if (fromSession && !path.isEmpty()) {
                onSessionPage = true;
                editing = restoreEditing;
                render(origin);
                origin.scroll.post(() -> origin.scroll.scrollTo(0, scroll));
                refresh.removeCallbacks(sessionTicker);
                refresh.postDelayed(sessionTicker, SESSION_REFRESH_MS);
            } else if (fromSession) showSession(currentSessionId);
            else showSessionList();
        });
        if (path.isEmpty()) documents.open();
        else documents.preview(path);
    }

    /** 循环切换分类方式：工作区 → 时间 → 进行状态 → 工作区。 */
    private void cycleListMode() {
        String mode = store.listMode();
        String next = "workspace".equals(mode) ? "time" : ("time".equals(mode) ? "status" : "workspace");
        store.setListMode(next);
        // 换分类后原来选中的组名在新视图里不存在，必须退回分组层。
        currentProject = "";
        resetScroll();
        showSessionList();
        String name = "workspace".equals(next) ? "按工作区" : ("time".equals(next) ? "按时间" : "按进行状态");
        showToast("分类：" + name);
    }

    /**
     * 操作菜单。
     *
     * 手势方向与面板位置必须一致：手指向左滑，是从右侧把面板拉出来（面板贴右边、从右滑入）。
     * 早期版本把面板放在左侧，手感上是「往左滑却从左边冒出来」，与直觉相反。
     *
     * 入场为短时过渡（面板位移 + 遮罩淡入，共约 180ms），手表性能有限，不做复杂转场。
     */
    private void showActionMenu(List<MenuItem> items) {
        if (isFinishing() || destroyed || menuOverlay != null) return;
        final FrameLayout overlay = new FrameLayout(this);
        overlay.setBackgroundColor(0xB3000000);

        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackground(ui.surface(WatchUi.SURFACE, 18));
        panel.setPadding(ui.dp(10), ui.dp(10), ui.dp(10), ui.dp(10));

        TextView title = ui.text("操作", 13, WatchUi.FG);
        title.setTypeface(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD);
        panel.addView(title);

        ScrollView scroll = new ScrollView(this);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        for (MenuItem item : items) {
            View row = ui.row(item.title, item.subtitle, () -> {
                dismissMenu(overlay, panel);
                // 等关闭动画走完再切换页面，避免动画被打断。
                overlay.postDelayed(item.action, 150);
            });
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
            params.setMargins(0, ui.dp(6), 0, 0);
            list.addView(row, params);
        }
        scroll.addView(list, new ScrollView.LayoutParams(-1, -2));
        panel.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1f));

        // 面板占屏幕右侧约 82%，贴右边缘；左侧留出的窄条可点击关闭。
        int panelWidth = Math.round(getResources().getDisplayMetrics().widthPixels * 0.82f);
        FrameLayout.LayoutParams panelParams = new FrameLayout.LayoutParams(panelWidth, -1, Gravity.END);
        panelParams.setMargins(0, ui.dp(6), ui.dp(6), ui.dp(6));
        overlay.addView(panel, panelParams);
        overlay.setOnClickListener(v -> dismissMenu(overlay, panel));

        View rootView = getWindow().getDecorView().findViewById(android.R.id.content);
        if (rootView instanceof android.view.ViewGroup) {
            ((android.view.ViewGroup) rootView).addView(overlay,
                    new android.view.ViewGroup.LayoutParams(-1, -1));
            menuOverlay = overlay;
        }

        // 入场：面板从右外侧滑入，遮罩淡入。
        panel.setTranslationX(panelWidth);
        panel.setAlpha(0.6f);
        overlay.setAlpha(0f);
        overlay.animate().alpha(1f).setDuration(140).start();
        panel.animate().translationX(0f).alpha(1f).setDuration(180).start();
    }

    /** 关闭菜单：面板滑出右侧、遮罩淡出；菜单状态立即释放，动画结束只负责移除视图。 */
    private void dismissMenu(final View overlay, final View panel) {
        if (overlay == null) return;
        if (menuOverlay == overlay) menuOverlay = null;
        if (overlay.getParent() == null) {
            return;
        }
        panel.animate().translationX(panel.getWidth()).alpha(0.6f).setDuration(150).start();
        overlay.animate().alpha(0f).setDuration(150).withEndAction(() -> {
            android.view.ViewGroup parent = (android.view.ViewGroup) overlay.getParent();
            if (parent != null) parent.removeView(overlay);
        }).start();
    }

    /** 步骤列表的容器；非空时表示当前屏幕上已有可原位更新的列表。 */
    private LinearLayout contentArea;

    /**
     * 已展开的工具组与单条明细。
     *
     * 界面用「重建整屏」刷新，展开状态若不记在这里，每次自动刷新（会话页每 4 秒一次）
     * 都会把用户刚点开的详情缩回去——这正是「点了展开却看不到内容」的直接原因。
     * 键是 {@link #groupKey} 与它拼上组内下标。
     */
    private final java.util.Set<String> openGroups = new java.util.HashSet<>();
    private final java.util.Set<String> openRows = new java.util.HashSet<>();

    /** 往内容区填充步骤（或只看对话时的消息）。 */
    private void fillContent() {
        if (contentArea == null) return;
        contentArea.removeAllViews();
        if (showAllSteps) {
            renderSteps(contentArea);
        } else {
            renderMessagesOnly(contentArea);
        }
        if (currentRunning) {
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
            params.setMargins(0, ui.dp(2), 0, ui.dp(8));
            contentArea.addView(ui.text("AI 正在处理…", 11, WatchUi.MUTED), params);
        }
    }

    /**
     * 内容变化时只更新列表区。
     *
     * 刷新（自动或手动）走这里而不是重建整屏：标题、按钮、滚动位置全部原样保留，
     * 用户看到的是内容增长而不是整页闪一下。
     */
    private void refreshSessionContent() {
        if (contentArea == null || contentArea.getParent() == null) {
            renderSession("");
            return;
        }
        fillContent();
    }

    /** 会话页副标题：状态 + 当前模型 + 上下文占用。 */
    private String sessionSubtitle() {
        StringBuilder builder = new StringBuilder();
        if (currentRunning) builder.append("正在运行");
        else if (currentAsk != null) builder.append("等你回答");
        else builder.append("空闲");
        if (usage != null && usage.contextWindow > 0) {
            builder.append(" · 上下文 ").append(usage.percent).append("%");
        }
        return builder.toString();
    }

    private LinearLayout.LayoutParams weighted(int rightDp) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, -2, 1f);
        params.setMargins(0, 0, ui.dp(rightDp), 0);
        return params;
    }

    /**
     * 按电脑上的观感逐条列出：正文，以及两段正文之间的工具调用。
     *
     * 分组依据是**正文输出**，不是「相邻的工具步骤」：中继为每次工具调用插了一条
     * 空文本的助手步骤（它只承载工具清单），所以相邻的工具步骤几乎从不相邻，
     * 按相邻关系分组会让每次调用各自成组，一屏塞满几十张单条卡片。
     * 这里把两段正文之间的全部工具调用并成一组，空文本消息不参与分隔。
     *
     * 折叠分两级：组卡片点开是这次连续调用的清单，再点某一条才看它的参数与结果。
     */
    private void collapseProcess() {
        openRows.clear();
        openGroups.clear();
    }

    private void renderSteps(LinearLayout container) {
        if (steps.isEmpty()) {
            container.addView(ui.text("还没有内容", 12, WatchUi.MUTED));
            return;
        }
        for (int start = 0; start < steps.size();) {
            int end = start + 1;
            while (end < steps.size() && !"user".equals(steps.get(end).role)) end++;
            if ("user".equals(steps.get(start).role)) {
                renderRange(container, start, start + 1);
                start++;
            }
            int answer = end - 1;
            while (answer >= start && ("tool".equals(steps.get(answer).kind)
                    || steps.get(answer).text.trim().isEmpty())) answer--;
            if ((end < steps.size() || (!currentRunning && currentAsk == null)) && answer >= start) {
                List<Api.Step> process = new ArrayList<>();
                for (int j = start; j < end; j++) {
                    Api.Step row = steps.get(j);
                    if (j != answer && (!row.text.isEmpty() || !row.thinking.isEmpty() || "tool".equals(row.kind)))
                        process.add(row);
                }
                Api.Step reply = steps.get(answer);
                if (!process.isEmpty()) {
                    String key = "process:" + reply.seq;
                    final int first = start, last = answer, limit = end;
                    LinearLayout detail = new LinearLayout(this);
                    detail.setOrientation(LinearLayout.VERTICAL);
                    String label = "过程 · " + process.size() + " 步";
                    boolean expanded = openGroups.contains(key);
                    TextView button = ui.button(label + (expanded ? " ▴" : " ▾"), false, () -> {});
                    Runnable fill = () -> {
                        renderRange(detail, first, last);
                        renderRange(detail, last + 1, limit);
                    };
                    if (expanded) fill.run();
                    detail.setVisibility(expanded ? View.VISIBLE : View.GONE);
                    button.setOnClickListener(v -> {
                        boolean open = detail.getVisibility() != View.VISIBLE;
                        if (open && detail.getChildCount() == 0) fill.run();
                        if (open) openGroups.add(key); else openGroups.remove(key);
                        detail.setVisibility(open ? View.VISIBLE : View.GONE);
                        button.setText(label + (open ? " ▴" : " ▾"));
                    });
                    addTo(container, button, 0, 5);
                    addTo(container, detail, 0, 0);
                }
                for (int j = start; j < end; j++) {
                    Api.Step row = steps.get(j);
                    if (j == answer) renderRange(container, j, j + 1);
                    else if (!row.files.isEmpty() && !"tool".equals(row.kind)) {
                        Api.Step links = new Api.Step();
                        links.files.addAll(row.files);
                        addTo(container, messageBubble(links), 0, 6);
                    }
                }
            } else renderRange(container, start, end);
            start = end;
        }
    }


    private void renderRange(LinearLayout container, int start, int end) {
        List<Api.Step> group = new ArrayList<>();
        List<Api.Step> thoughts = new ArrayList<>();
        for (int i = start; i < end; i++) {
            Api.Step step = steps.get(i);

            // 「思考」是独立的一步（中继把它从正文里拆出来了）。
            // 与工具调用用同一套交互：平时收成一行「思考 N 条」，点开列出清单，
            // 再点某一条才看全文。这样长会话里不会被大段推理淹掉，
            // 也不会像以前那样因为塞进正文而被截断。
            if (!step.thinking.isEmpty()) thoughts.add(step);
            if ("thinking".equals(step.kind)) continue;

            if ("tool".equals(step.kind)) {
                group.add(step);
                continue;
            }
            if (step.text.trim().isEmpty() && step.files.isEmpty()) continue;

            // 正文本身是一道分隔：先把上一段的思考与工具调用各自收成一坨。
            if (!thoughts.isEmpty()) {
                addTo(container, thinkingGroup(thoughts), 0, 6);
                thoughts = new ArrayList<>();
            }
            if (!group.isEmpty()) {
                addTo(container, toolGroup(group), 0, 6);
                group = new ArrayList<>();
            }
            addTo(container, stepLabel(step, i + 1), 0, 3);
            addTo(container, messageBubble(step), 0, 6);
        }
        if (!thoughts.isEmpty()) addTo(container, thinkingGroup(thoughts), 0, 6);
        if (!group.isEmpty()) addTo(container, toolGroup(group), 0, 6);
    }

    /**
     * 思考分组卡片：与工具调用完全一致的交互。
     *
     * 收起时是一行「思考 N 条」加一段摘要；点开列出这一段推理的清单，
     * 再点某一条才看全文。早先把思考塞进正文步骤里、只留 1200 字，
     * 结果既看不到完整推理，长会话里还会把正文挤下去。
     */
    private View thinkingGroup(final List<Api.Step> group) {
        LinearLayout card = ui.card();
        final String key = "thinkgroup:" + (group.get(0).seq);

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.addView(ui.chip("思考", WatchUi.ACCENT));
        header.addView(ui.text(" " + group.size() + " 条", 12, WatchUi.FG));
        card.addView(header);

        // 收起时的摘要：第一条思考的开头。
        String preview = group.get(0).thinking == null ? "" : group.get(0).thinking.trim();
        TextView summaryView = ui.text(cut(firstLine(preview), 80), 11, WatchUi.MUTED);
        summaryView.setPadding(0, ui.dp(6), 0, 0);
        summaryView.setMaxLines(2);
        summaryView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        card.addView(summaryView);

        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setVisibility(View.GONE);

        final List<View> details = new ArrayList<>();
        final List<View> lines = new ArrayList<>();
        for (int i = 0; i < group.size(); i++) {
            final Api.Step step = group.get(i);
            final String rowKey = key + "#" + i;

            LinearLayout rowBox = new LinearLayout(this);
            rowBox.setOrientation(LinearLayout.VERTICAL);
            rowBox.setMinimumHeight(ui.dp(48));

            String body = step.thinking == null ? "" : step.thinking.trim();
            TextView line = ui.text(cut(firstLine(body), 90), 10, WatchUi.MUTED);
            line.setPadding(ui.dp(2), ui.dp(5), 0, 0);
            line.setMaxLines(2);
            line.setEllipsize(android.text.TextUtils.TruncateAt.END);
            rowBox.addView(line);

            // 全文用 Markdown 渲染：思考里常带列表、代码片段，等宽显示更好读。
            TextView full = new TextView(this);
            full.setTextSize(10);
            full.setTextColor(WatchUi.MUTED);
            full.setLineSpacing(ui.dp(1), 1f);
            if (group.size() == 1 && openGroups.contains(key)) openRows.add(rowKey);
            if (openRows.contains(rowKey)) full.setText(Markdown.render(body, WatchUi.MUTED,
                    WatchUi.ACCENT, WatchUi.MUTED, WatchUi.SURFACE_HI));
            full.setPadding(ui.dp(2), ui.dp(4), 0, ui.dp(4));
            full.setVisibility(View.GONE);
            rowBox.addView(full);

            rowBox.setFocusable(true);
            rowBox.setClickable(true);
            rowBox.setOnClickListener(v -> {
                boolean open = full.getVisibility() != View.VISIBLE;
                if (open && full.length() == 0) full.setText(Markdown.render(body, WatchUi.MUTED,
                        WatchUi.ACCENT, WatchUi.MUTED, WatchUi.SURFACE_HI));
                full.setVisibility(open ? View.VISIBLE : View.GONE);
                line.setVisibility(open ? View.GONE : View.VISIBLE);
                if (open) openRows.add(rowKey);
                else openRows.remove(rowKey);
            });
            details.add(full);
            lines.add(line);
            list.addView(rowBox);
        }
        card.addView(list);

        TextView toggle = ui.text("展开", 10, WatchUi.ACCENT);
        toggle.setPadding(0, ui.dp(6), 0, 0);
        card.addView(toggle);

        final TextView summary = summaryView;
        final TextView toggleView = toggle;
        View.OnClickListener expand = v -> {
            if (group.size() == 1 && list.getVisibility() != View.VISIBLE
                    && details.get(0).getVisibility() == View.GONE) ((View) lines.get(0).getParent()).performClick();
            toggleThinking(key, list, summary, toggleView);
        };
        toggle.setOnClickListener(expand);
        header.setOnClickListener(expand);
        summary.setOnClickListener(expand);

        restoreThinking(key, list, summary, toggle, details, lines);
        return card;
    }

    /** 开合一个思考分组，并记住状态。 */
    private void toggleThinking(String key, View list, TextView summary, TextView toggle) {
        boolean open = list.getVisibility() != View.VISIBLE;
        list.setVisibility(open ? View.VISIBLE : View.GONE);
        summary.setVisibility(open ? View.GONE : View.VISIBLE);
        toggle.setText(open ? "收起" : "展开");
        if (open) openGroups.add(key);
        else openGroups.remove(key);
    }

    /** 整屏重建后恢复思考分组的展开状态（直接设可见性，不走动画）。 */
    private void restoreThinking(String key, View list, TextView summary, TextView toggle,
                                 List<View> details, List<View> lines) {
        boolean expanded = openGroups.contains(key);
        list.setVisibility(expanded ? View.VISIBLE : View.GONE);
        summary.setVisibility(expanded ? View.GONE : View.VISIBLE);
        toggle.setText(expanded ? "收起" : "展开");
        for (int i = 0; i < details.size(); i++) {
            boolean open = openRows.contains(key + "#" + i);
            details.get(i).setVisibility(open ? View.VISIBLE : View.GONE);
            if (i < lines.size()) lines.get(i).setVisibility(open ? View.GONE : View.VISIBLE);
        }
    }

    /**
     * 思考块：默认折叠成一行「思考」，点开看内容。
     *
     * 视觉上刻意比正文弱：左侧一条细竖线、灰色小字、无实心底色。
     * 这样它既能在对话里看得到（用户要求），又不会把正文淹掉。
     * 展开状态记在 openRows 里——界面是重建整屏刷新，只存在视图上会被下一次刷新收回。
     */
    private View thinkingBlock(final Api.Step step) {
        final String key = "think:" + step.seq;
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.HORIZONTAL);

        // 左侧竖线：靠 MATCH_PARENT 跟着文字高度走。
        View bar = new View(this);
        bar.setBackgroundColor(WatchUi.LINE);
        LinearLayout.LayoutParams barParams =
                new LinearLayout.LayoutParams(ui.dp(2), LinearLayout.LayoutParams.MATCH_PARENT);
        barParams.setMargins(0, ui.dp(2), ui.dp(8), ui.dp(2));
        wrap.addView(bar, barParams);

        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams bodyParams =
                new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        wrap.addView(body, bodyParams);

        TextView header = ui.text("思考", 10, WatchUi.MUTED);
        body.addView(header);

        final TextView detail = ui.text(cut(step.thinking, 1200), 11, WatchUi.MUTED);
        detail.setPadding(0, ui.dp(4), 0, 0);
        boolean open = openRows.contains(key);
        detail.setVisibility(open ? View.VISIBLE : View.GONE);
        body.addView(detail);
        header.setText(open ? "思考 ▾" : "思考 ▸");

        // 折叠状态只挂在标题上；内容区保留可长按复制等系统行为。
        header.setOnClickListener(v -> {
            boolean nowOpen = detail.getVisibility() == View.VISIBLE;
            detail.setVisibility(nowOpen ? View.GONE : View.VISIBLE);
            header.setText(nowOpen ? "思考 ▸" : "思考 ▾");
            if (nowOpen) openRows.remove(key);
            else openRows.add(key);
            lastInteractionAt = System.currentTimeMillis();
        });
        return wrap;
    }

    /** 正文气泡：按 Markdown 渲染，用户消息用强调色。 */
    private View messageBubble(Api.Step step) {
        boolean user = "user".equals(step.role);
        CharSequence rendered = Markdown.render(cut(step.text, 2400),
                user ? WatchUi.ON_ACCENT : WatchUi.FG,
                user ? WatchUi.ON_ACCENT : WatchUi.ACCENT,
                user ? WatchUi.ON_ACCENT : WatchUi.MUTED,
                WatchUi.SURFACE_HI);
        java.util.LinkedHashSet<String> links = FileLinks.scan(step.text);
        for (String file : step.files) links.add(FileLinks.target(file));
        links.remove("");
        SpannableStringBuilder body = new SpannableStringBuilder(rendered);
        for (android.text.Annotation span : body.getSpans(0, body.length(), android.text.Annotation.class)) {
            if (!"href".equals(span.getKey())) continue;
            String target = FileLinks.target(span.getValue());
            if (target.isEmpty()) continue;
            body.setSpan(new android.text.style.ClickableSpan() {
                @Override public void onClick(View view) { openLink(target); }
                @Override public void updateDrawState(android.text.TextPaint paint) {
                    paint.setUnderlineText(true);
                    paint.setColor(user ? WatchUi.ON_ACCENT : WatchUi.ACCENT);
                }
            }, body.getSpanStart(span), body.getSpanEnd(span), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            links.remove(target);
        }
        if (links.isEmpty()) return ui.bubbleRich(body, user);
        LinearLayout group = new LinearLayout(this);
        group.setOrientation(LinearLayout.VERTICAL);
        if (body.length() > 0) group.addView(ui.bubbleRich(body, user));
        for (String link : links) {
            String name = link.substring(Math.max(link.lastIndexOf('/'), link.lastIndexOf('\\'))+1);
            addTo(group, ui.row(name.isEmpty() ? link : name, FileLinks.web(link) ? "浏览器打开" : "打开文件",
                    () -> openLink(link)), 4, 0);
        }
        return group;
    }

    /**
     * 一组工具调用的折叠卡片。
     *
     * 折叠态只显示「N 次工具调用」与涉及的工具名；第一次展开列出这次连续调用的清单，
     * 点清单里的某一条才展开它的参数与结果。单条时标题直接用工具名，读起来更自然。
     */
    private View toolGroup(List<Api.Step> group) {
        LinearLayout card = ui.card();
        // 每组一个稳定的编号，用于记住展开状态（自动刷新重建视图后要还原）。
        final String key = groupKey(group);

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        boolean anyError = false;
        boolean anyRunning = false;
        StringBuilder labels = new StringBuilder();
        for (Api.Step step : group) {
            if (step.isError) anyError = true;
            if ("running".equals(step.status)) anyRunning = true;
            String label = step.label.isEmpty() ? "工具" : step.label;
            if (labels.indexOf(label) < 0) {
                if (labels.length() > 0) labels.append('、');
                labels.append(label);
            }
        }
        header.addView(ui.chip(anyRunning ? "进行中" : (anyError ? "有失败" : "完成"),
                anyRunning ? WatchUi.WARN : (anyError ? WatchUi.DANGER : WatchUi.OK)));
        header.addView(ui.text(" " + labels, 12, WatchUi.FG));
        card.addView(header);

        // 折叠态的一行摘要：第一条的参数或结果。
        String summary = summaryOf(group);
        TextView summaryView = ui.text(summary, 11, WatchUi.MUTED);
        summaryView.setPadding(0, ui.dp(6), 0, 0);
        summaryView.setMaxLines(2);
        summaryView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        card.addView(summaryView);

        // 第一级：这次连续调用的清单，每行可点开看单条详情。
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setVisibility(View.GONE);
        final List<View> rowDetails = new ArrayList<>();
        final List<View> rowLines = new ArrayList<>();
        Runnable populate = () -> {
            if (list.getChildCount() != 0) return;
            for (int i = 0; i < group.size(); i++) {
                final Api.Step step = group.get(i);
                final String rowKey = key + "#" + i;
                // 整行可点：点标题、点描述、点行的空白处都算「这一条」。
                // 只把监听器挂在标题那一小块上时，点行内其它位置会落到外层卡片上，
                // 结果是「想展开这一条，却把整组收了起来」。
                LinearLayout rowBox = new LinearLayout(this);
                rowBox.setOrientation(LinearLayout.VERTICAL);
                rowBox.setMinimumHeight(ui.dp(48));

                LinearLayout rowHead = new LinearLayout(this);
                rowHead.setOrientation(LinearLayout.HORIZONTAL);
                rowHead.setPadding(0, ui.dp(5), 0, 0);
                rowHead.addView(ui.chip(statusMark(step), statusColor(step)));
                String label = step.label.isEmpty() ? "工具" : step.label;
                rowHead.addView(ui.text(" " + label, 11, WatchUi.FG));
                rowBox.addView(rowHead);

                String detailLine = step.detail.isEmpty() ? firstLine(step.result) : shortenPaths(step.detail);
                TextView line = ui.text(detailLine, 10, WatchUi.MUTED);
                line.setPadding(ui.dp(2), ui.dp(3), 0, 0);
                line.setMaxLines(2);
                line.setEllipsize(android.text.TextUtils.TruncateAt.END);
                rowBox.addView(line);

                // 第二级：单条工具的参数、改动文件与结果。
                TextView full = ui.text(openRows.contains(rowKey) ? toolDetailText(step) : "", 10,
                        step.isError ? WatchUi.DANGER : WatchUi.MUTED);
                full.setPadding(ui.dp(2), ui.dp(4), 0, 0);
                full.setVisibility(View.GONE);
                rowBox.addView(full);

                rowBox.setFocusable(true);
                rowBox.setClickable(true);
                rowBox.setOnClickListener(v -> {
                    boolean open = full.getVisibility() != View.VISIBLE;
                    if (open && full.length() == 0) full.setText(toolDetailText(step));
                    full.setVisibility(open ? View.VISIBLE : View.GONE);
                    line.setVisibility(open ? View.GONE : View.VISIBLE);
                    if (open) openRows.add(rowKey);
                    else openRows.remove(rowKey);
                });
                rowDetails.add(full);
                rowLines.add(line);
                list.addView(rowBox);
            }
        };
        if (openGroups.contains(key)) populate.run();
        card.addView(list);

        TextView toggle = ui.text(group.size() > 1 ? "展开 " + group.size() + " 项 ▾" : "展开 ▾", 10, WatchUi.ACCENT);
        toggle.setPadding(0, ui.dp(6), 0, 0);
        card.addView(toggle);

        // 还原上一次的展开状态：自动刷新会整片重建视图，不留这份记忆的话，
        // 用户刚点开的详情会在下一次刷新（会话页每 4 秒一次）时缩回去。
        boolean expanded = openGroups.contains(key);
        restoreCollapsed(list, toggle, summaryView, expanded, group.size());
        for (int i = 0; i < rowDetails.size(); i++) {
            boolean rowOpen = openRows.contains(key + "#" + i);
            rowDetails.get(i).setVisibility(rowOpen ? View.VISIBLE : View.GONE);
            rowLines.get(i).setVisibility(rowOpen ? View.GONE : View.VISIBLE);
        }

        View.OnClickListener toggleGroup = v -> {
            // 参数是「目标状态」：当前可见说明该收起，不可见说明该展开。
            boolean targetOpen = list.getVisibility() != View.VISIBLE;
            if (targetOpen) {
                populate.run();
                openGroups.add(key);
            }
            else {
                openGroups.remove(key);
                // 收起整组时连带收起内部明细，下次打开是干净的清单。
                for (int i = 0; i < rowDetails.size(); i++) {
                    rowDetails.get(i).setVisibility(View.GONE);
                    rowLines.get(i).setVisibility(View.VISIBLE);
                    openRows.remove(key + "#" + i);
                }
            }
            toggleCollapsed(list, toggle, summaryView, targetOpen, group.size());
        };
        // 收组只认标题、摘要与那行「展开/收起」提示；清单区域留给单条明细，
        // 否则「点这一条」会先被卡片抢走，变成把整组收起来。
        header.setOnClickListener(toggleGroup);
        header.setFocusable(true);
        header.setClickable(true);
        summaryView.setOnClickListener(toggleGroup);
        summaryView.setFocusable(true);
        summaryView.setClickable(true);
        toggle.setOnClickListener(toggleGroup);
        toggle.setFocusable(true);
        toggle.setClickable(true);
        return card;
    }

    /** 组内第一条工具步骤的位置与名字，用于在多次重建之间认出同一组。 */
    private static String groupKey(List<Api.Step> group) {
        Api.Step first = group.get(0);
        return first.seq + ":" + first.name;
    }

    /** 还原展开状态：直接设可见性，不做动画，否则整屏重建时会在每张卡片上闪一遍。 */
    private void restoreCollapsed(View list, TextView toggle, View summary, boolean expanded, int count) {
        list.animate().cancel();
        list.setAlpha(1f);
        list.setVisibility(expanded ? View.VISIBLE : View.GONE);
        summary.setVisibility(expanded ? View.GONE : View.VISIBLE);
        toggle.setText(expanded ? "收起 ▴" : (count > 1 ? "展开 " + count + " 项 ▾" : "展开 ▾"));
    }

    /**
     * 用户点击后的展开/收起。
     *
     * 展开时隐藏摘要（清单里已有全部信息），折叠时恢复；动画用 alpha 渐显，
     * 手表上不宜做复杂转场。
     */
    private void toggleCollapsed(View list, TextView toggle, View summary, boolean expanded, int count) {
        if (expanded) {
            summary.setVisibility(View.GONE);
            animateExpand(list);
            toggle.setText("收起 ▴");
        } else {
            animateCollapse(list);
            summary.setVisibility(View.VISIBLE);
            toggle.setText(count > 1 ? "展开 " + count + " 项 ▾" : "展开 ▾");
        }
    }

    /**
     * 切换折叠状态。
     *
     * 展开时隐藏摘要（明细里已有全部信息），折叠时恢复；动画用 alpha + 高度渐显，
     * 手表上不宜做复杂转场。
     */
    private void setCollapsed(View card, View details, TextView toggle, View summary,
                              boolean collapsed, int count) {
        if (collapsed) {
            animateCollapse(details);
            summary.setVisibility(View.VISIBLE);
            toggle.setText(count > 1 ? "展开 " + count + " 项 ▾" : "展开 ▾");
        } else {
            summary.setVisibility(View.GONE);
            animateExpand(details);
            toggle.setText("收起 ▴");
        }
    }

    /** 展开：先可见再淡入，避免突兀。 */
    private void animateExpand(View details) {
        details.setVisibility(View.VISIBLE);
        details.setAlpha(0f);
        details.animate().alpha(1f).setDuration(140).start();
    }

    /** 收起：淡出后隐藏。 */
    private void animateCollapse(View details) {
        if (details.getVisibility() != View.VISIBLE) return;
        details.animate().alpha(0f).setDuration(110).withEndAction(() -> {
            details.setVisibility(View.GONE);
            details.setAlpha(1f);
        }).start();
    }

    /** 折叠态摘要：优先显示第一条的参数，没有就显示结果首行。 */
    private String summaryOf(List<Api.Step> group) {
        for (Api.Step step : group) {
            if (!step.detail.isEmpty()) return shortenPaths(step.detail);
        }
        for (Api.Step step : group) {
            if (!step.result.isEmpty()) return firstLine(step.result);
        }
        return "";
    }

    /** 取首行并压短，用于折叠摘要。 */
    private static String firstLine(String text) {
        String value = text == null ? "" : text.trim();
        int end = value.indexOf('\n');
        if (end > 0) value = value.substring(0, end);
        if (value.length() > 90) value = value.substring(0, 90) + "…";
        return value;
    }

    /**
     * 展开后单条工具的完整文本：参数、改动文件、结果。
     *
     * 拼成一段纯文本再一次渲染，而不是多个视图叠起来——手表上一次重建会同时
     * 生成所有卡片的明细，视图数量直接决定滚动是否跟手。
     */
    private CharSequence toolDetailText(Api.Step step) {
        StringBuilder builder = new StringBuilder();
        if (!step.detail.isEmpty()) {
            builder.append(shortenPaths(step.detail));
        }
        if (!step.files.isEmpty()) {
            if (builder.length() > 0) builder.append("\n\n");
            builder.append("改动文件：");
            for (int i = 0; i < step.files.size() && i < 6; i++) {
                if (i > 0) builder.append('\n');
                builder.append("· ").append(shortPath(step.files.get(i)));
            }
            if (step.files.size() > 6) builder.append("\n· 等 ").append(step.files.size()).append(" 个文件");
        }
        String result = step.result.isEmpty() ? "（还在执行）" : cut(shortenPaths(step.result), 3000);
        if (builder.length() > 0) builder.append("\n\n");
        builder.append(result);
        // 结果常是 Markdown（很多工具输出本身就是 .md 内容），一并渲染。
        return Markdown.render(builder.toString(),
                step.isError ? WatchUi.DANGER : WatchUi.MUTED,
                WatchUi.ACCENT, WatchUi.MUTED, WatchUi.SURFACE_HI);
    }

    /** 往任意容器里加视图（走 WatchUi 以保证圆屏四角安全）。 */
    private void addTo(LinearLayout container, View view, int top, int bottom) {
        ui.addTo(container, view, top, bottom);
    }

    // ------------------------------------------------------------ 子任务与计划

    /** 当前父会话派生的子任务。 */
    private final List<Api.Subagent> subagents = new ArrayList<>();
    /** 当前会话的计划与任务。 */
    private Api.Plan plan;
    private boolean onSubagentPage;
    private boolean onPlanPage;
    /** 子任务页对应的父会话（从子任务点进对话后，返回要回到这里）。 */
    private String subagentParentId = "";
    private String subagentParentTitle = "";
    /** 两个新页面的内容指纹，避免定时刷新时无变化也重建整屏。 */
    private int lastSubagentSignature;
    private int lastPlanSignature;
    /**
     * 会话页的返回目标：`subagents` 表示回子任务列表，空串表示回项目列表。
     *
     * 子任务对话复用的是普通会话页（子会话与普通会话同构），所以「返回」要按
     * 进入路径决定去哪，不能一律回项目列表。
     */
    private String sessionReturnTo = "";

    /**
     * 当前是否停在会话列表页。
     *
     * 列表的定时刷新与它的响应回调都以这个为准：此前只判断 `onSessionPage`，
     * 于是停在文件页（它会把 onSessionPage 置 false）时，列表刷新一到就会把
     * 文件页整屏覆盖掉。子任务页与计划页同样不能被覆盖，因此统一走这里。
     */
    private boolean onListPage() {
        return !onSessionPage && !onFilePage && !onSubagentPage && !onPlanPage && !onRemotePage;
    }

    /** 菜单入口：用当前会话作父会话，进入子任务列表。 */
    private void openSubagentPage() {
        if (currentSessionId.isEmpty()) {
            showToast("还没有打开会话");
            return;
        }
        showSubagentList(currentSessionId, currentSessionTitle);
    }

    /** 进入子任务列表页。 */
    private void showSubagentList(String parentId, String parentTitle) {
        subagentParentId = parentId;
        subagentParentTitle = parentTitle;
        onSubagentPage = true;
        onSessionPage = false;
        onFilePage = false;
        onPlanPage = false;
        editing = true;
        subagents.clear();
        // 换页面要回顶部：render() 默认保留上一页的滚动位置，否则新页面会停在
        // 中间、连标题都看不见（实测从长对话点进子任务页就是这样）。
        resetScroll();
        refreshSubagentPage("正在读取子任务…");
        loadSubagents(false);
        refresh.removeCallbacks(subagentTicker);
        refresh.postDelayed(subagentTicker, SESSION_REFRESH_MS);
    }

    /** 拉取子任务列表；silent 为真时只在内容变化后重绘。 */
    private void loadSubagents(final boolean silent) {
        if (!store.paired() || subagentParentId.isEmpty()) return;
        api.get(baseUrl(), "/api/subagents?id=" + Api.urlEncode(subagentParentId), store.token(), result -> {
            if (destroyed || !onSubagentPage) return;
            if (!result.ok) {
                // 静默刷新失败时保持现有画面，避免错误页反复重绘。
                if (!silent) refreshSubagentPage(result.error);
                return;
            }
            List<Api.Subagent> loaded = Api.parseSubagents(result.value);
            int signature = subagentSignature(loaded);
            if (silent && signature == lastSubagentSignature) return;
            lastSubagentSignature = signature;
            subagents.clear();
            subagents.addAll(loaded);
            refreshSubagentPage("");
        });
    }

    /** 子任务列表的内容指纹。 */
    private int subagentSignature(List<Api.Subagent> list) {
        int signature = list.size() * 31;
        for (Api.Subagent subagent : list) {
            signature = signature * 31 + subagent.id.hashCode() + subagent.state.hashCode()
                    + (int) (subagent.settledMs % 1000) + (int) subagent.steps;
        }
        return signature;
    }

    /** 画子任务列表页（只渲染，不发请求）。 */
    private void refreshSubagentPage(String hint) {
        WatchUi.Page page = ui.page();
        ui.heading(page, "子任务", subagentParentTitle.isEmpty() ? "" : clipLine(subagentParentTitle, 12));
        if (!hint.isEmpty()) ui.add(page, ui.text(hint, 11, WatchUi.MUTED), 0, 8);

        if (subagents.isEmpty()) {
            ui.add(page, ui.text("这个会话还没有派生过子任务。", 11, WatchUi.MUTED), 0, 10);
        } else {
            int running = 0;
            for (Api.Subagent subagent : subagents) if (subagent.running) running += 1;
            ui.add(page, ui.text("共 " + subagents.size() + " 个" + (running > 0 ? "，其中 " + running + " 个在跑" : ""),
                    10, WatchUi.MUTED), 0, 8);
            for (final Api.Subagent subagent : subagents) {
                LinearLayout card = ui.card();
                card.addView(ui.text(clipLine(subagent.label, 24), 12, WatchUi.FG));
                TextView state = ui.text(subagent.subtitle(), 10, subagent.stateColor());
                card.addView(state);
                card.setOnClickListener(v -> openSubagent(subagent));
                card.setFocusable(true);
                card.setClickable(true);
                ui.add(page, card, 0, 6);
            }
        }
        ui.add(page, ui.button("返回会话", false, this::backToSessionFromSubagents), 6, 0);
        page.setOnSwipeRight(this::backToSessionFromSubagents);
        page.setOnSwipeLeft(() -> showActionMenu(menuForSubagents()));
        render(page);
    }

    /** 从子任务页回到它所属的父会话。 */
    private void backToSessionFromSubagents() {
        onSubagentPage = false;
        editing = false;
        onSessionPage = true;
        sessionReturnTo = "";
        // 进过子任务对话后 currentSessionId 已经指向子会话，这里必须显式回到父会话，
        // 否则「返回会话」会把用户送回刚才那个子任务。
        if (!subagentParentId.isEmpty()) {
            currentParent = currentChildMode = "";
            currentSessionId = subagentParentId;
            currentSessionTitle = subagentParentTitle;
            store.setLastSession(currentSessionId, currentSessionTitle);
            lastContentSignature = 0;
        }
        resetScroll();
        renderSession("");
        loadSession(currentSessionId, false);
    }

    /** 打开某个子任务自己的对话：复用普通会话页。 */
    private void openSubagent(Api.Subagent subagent) {
        onSubagentPage = false;
        editing = false;
        // showSession 会把返回目标重置成「项目列表」，因此子任务标记要在它之后设。
        showSession(subagent.id);
        currentParent = subagentParentId;
        currentChildMode = subagent.mode;
        sessionReturnTo = "subagents";
        // showSession 的标题取自会话列表，子任务不在那个列表里，这里补上。
        currentSessionTitle = subagent.label;
        // 子任务的对话只是「进去看一眼」，不该成为下次启动恢复的会话：
        // 那会把用户直接丢进一个子代理的历史里，连它属于谁都看不出来。
        store.setLastSession(subagentParentId, subagentParentTitle);
        renderSession("");
    }

    /** 子任务页的操作菜单。 */
    private List<MenuItem> menuForSubagents() {
        List<MenuItem> items = new ArrayList<>();
        items.add(new MenuItem("刷新", "重新拉取子任务", () -> {
            refreshSubagentPage("正在刷新…");
            loadSubagents(false);
        }));
        items.add(new MenuItem("设置", "连接地址与配对", this::showConnect));
        items.add(new MenuItem("返回会话", "回到这个会话", this::backToSessionFromSubagents));
        return items;
    }

    /** 进入计划与任务页。 */
    private void showPlan() {
        onPlanPage = true;
        onSessionPage = false;
        onFilePage = false;
        onSubagentPage = false;
        editing = true;
        plan = null;
        // 同子任务页：换页面必须回到顶部，否则标题被上一页的滚动位置带出屏幕。
        resetScroll();
        refreshPlanPage("正在读取计划…");
        loadPlan(false);
        refresh.removeCallbacks(planTicker);
        refresh.postDelayed(planTicker, PLAN_REFRESH_MS);
    }

    /** 拉取计划与任务；数据来自会话响应里的 plan 块。 */
    private void loadPlan(final boolean silent) {
        if (!store.paired() || currentSessionId.isEmpty()) return;
        api.get(baseUrl(), "/api/session?id=" + Api.urlEncode(currentSessionId), store.token(), result -> {
            if (destroyed || !onPlanPage) return;
            if (!result.ok) {
                if (!silent) refreshPlanPage(result.error);
                return;
            }
            Api.Plan loaded = Api.parsePlan(result.value);
            int signature = planSignature(loaded);
            if (silent && signature == lastPlanSignature) return;
            lastPlanSignature = signature;
            plan = loaded;
            refreshPlanPage("");
        });
    }

    /** 计划页的内容指纹。 */
    private int planSignature(Api.Plan value) {
        int signature = 17;
        if (value == null) return signature;
        for (Api.Todo todo : value.todos) signature = signature * 31 + todo.content.hashCode() + todo.status.hashCode();
        for (Api.Member member : value.members) signature = signature * 31 + member.name.hashCode() + member.phase.hashCode();
        for (Api.TeamTask task : value.tasks) signature = signature * 31 + task.subject.hashCode() + task.status.hashCode();
        if (value.goal != null) signature = signature * 31 + value.goal.phase.hashCode() + (int) value.goal.rounds;
        return signature * 31 + (value.planActive ? 1 : 0) + (value.planPending ? 2 : 0);
    }

    /** 画计划与任务页（只渲染，不发请求）。 */
    private void refreshPlanPage(String hint) {
        WatchUi.Page page = ui.page();
        ui.heading(page, "计划与任务", currentSessionTitle.isEmpty() ? "" : clipLine(currentSessionTitle, 12));
        if (!hint.isEmpty()) ui.add(page, ui.text(hint, 11, WatchUi.MUTED), 0, 8);

        if (plan == null || plan.isEmpty()) {
            ui.add(page, ui.text("这个会话没有待办、任务或目标。", 11, WatchUi.MUTED), 0, 10);
        } else {
            if (plan.planActive || plan.planPending) {
                LinearLayout mode = ui.card();
                mode.addView(ui.text("计划模式", 11, WatchUi.ACCENT));
                mode.addView(ui.text(plan.planActive ? "正在计划模式：先出方案，不动手"
                        : "计划待确认", 10, WatchUi.MUTED));
                ui.add(page, mode, 0, 8);
            }

            if (plan.goal != null) {
                LinearLayout goal = ui.card();
                goal.addView(ui.text("目标", 11, WatchUi.ACCENT));
                goal.addView(ui.text(plan.goal.objective, 11, WatchUi.FG));
                StringBuilder meta = new StringBuilder(plan.goal.phaseText());
                String rounds = plan.goal.roundsText();
                if (!rounds.isEmpty()) meta.append(" · ").append(rounds);
                goal.addView(ui.text(meta.toString(), 10, plan.goal.phaseColor()));
                if (!plan.goal.blockedReason.isEmpty()) {
                    goal.addView(ui.text("受阻：" + plan.goal.blockedReason, 10, WatchUi.DANGER));
                }
                ui.add(page, goal, 0, 8);
            }

            if (!plan.todos.isEmpty()) {
                int done = 0;
                for (Api.Todo todo : plan.todos) if ("completed".equals(todo.status)) done += 1;
                LinearLayout todos = ui.card();
                todos.addView(ui.text("待办 " + done + "/" + plan.todos.size(), 11, WatchUi.ACCENT));
                for (Api.Todo todo : plan.todos) {
                    // 状态与正文必须同一行、且状态单独上色：分成两行时八条待办会糊成
                    // 一片，分不清哪一行状态属于哪一条。
                    SpannableStringBuilder line = new SpannableStringBuilder();
                    line.append(todo.statusText()).append("  ");
                    line.setSpan(new ForegroundColorSpan(todo.statusColor()), 0, line.length(),
                            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    line.append(todo.content);
                    TextView row = ui.text(line, 11, "completed".equals(todo.status) ? WatchUi.MUTED : WatchUi.FG);
                    row.setPadding(0, ui.dp(4), 0, 0);
                    todos.addView(row);
                }
                ui.add(page, todos, 0, 8);
            }

            if (!plan.members.isEmpty() || !plan.tasks.isEmpty()) {
                LinearLayout team = ui.card();
                team.addView(ui.text("团队", 11, WatchUi.ACCENT));
                for (Api.Member member : plan.members) {
                    SpannableStringBuilder line = new SpannableStringBuilder();
                    line.append(member.name).append(" · ");
                    line.append("lead".equals(member.role) ? "主持" : "成员").append(" · ");
                    int phaseStart = line.length();
                    line.append(member.phaseText());
                    line.setSpan(new ForegroundColorSpan(member.phaseColor()), phaseStart, line.length(),
                            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    if (!member.error.isEmpty()) line.append("：").append(member.error);
                    TextView row = ui.text(line, 10, WatchUi.FG);
                    row.setPadding(0, ui.dp(4), 0, 0);
                    team.addView(row);
                }
                for (Api.TeamTask task : plan.tasks) {
                    SpannableStringBuilder line = new SpannableStringBuilder();
                    line.append(task.statusText()).append("  ");
                    line.setSpan(new ForegroundColorSpan(task.statusColor()), 0, line.length(),
                            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    line.append(clipLine(task.subject, 20));
                    if (!task.owner.isEmpty()) line.append(" · ").append(task.owner);
                    TextView row = ui.text(line, 10, WatchUi.FG);
                    row.setPadding(0, ui.dp(4), 0, 0);
                    team.addView(row);
                }
                ui.add(page, team, 0, 8);
            }

            if (!plan.subagentLabel.isEmpty()) {
                ui.add(page, ui.text("这个会话本身是子任务：" + clipLine(plan.subagentLabel, 20), 10, WatchUi.MUTED), 0, 8);
            }
        }
        ui.add(page, ui.button("返回会话", false, this::backToSessionFromPlan), 6, 0);
        page.setOnSwipeRight(this::backToSessionFromPlan);
        page.setOnSwipeLeft(() -> showActionMenu(menuForPlan()));
        render(page);
    }

    /** 从计划页回到会话页。 */
    private void backToSessionFromPlan() {
        onPlanPage = false;
        editing = false;
        onSessionPage = true;
        resetScroll();
        renderSession("");
        loadSession(currentSessionId, false);
    }

    /** 计划页的操作菜单。 */
    private List<MenuItem> menuForPlan() {
        List<MenuItem> items = new ArrayList<>();
        items.add(new MenuItem("刷新", "重新拉取计划", () -> {
            refreshPlanPage("正在刷新…");
            loadPlan(false);
        }));
        items.add(new MenuItem("设置", "连接地址与配对", this::showConnect));
        items.add(new MenuItem("返回会话", "回到这个会话", this::backToSessionFromPlan));
        return items;
    }

    // ------------------------------------------------------------ 文件查看

    /** 会话里出现过的文件（由中继在 session 响应里给出）。 */
    private final List<Api.FileEntry> sessionFiles = new ArrayList<>();
    /** 当前是否停留在文件页（决定定时刷新要不要跳过）。 */
    private boolean onFilePage;
    /** 本次失败是否已经尝试过切换备用地址（避免无限循环）。 */
    private boolean alternateTried;

    /**
     * 文件列表页：列出这次会话里碰到的 md / txt / 代码文件。
     *
     * 只列「这次会话里出现过的」，不提供目录浏览——手表屏幕小，翻目录不如直接点，
     * 而且这样中继就不必把整台电脑的文件系统暴露出去。
     */
    private void showFileList() {
        onFilePage = true;
        onSessionPage = false;
        editing = true;
        refreshFiles("正在读取文件列表…");

        // 主动拉一次：菜单可能在会话数据回来之前就建好了，本地缓存的 sessionFiles
        // 此时还是空的。用当前会话的响应刷新它，再重画列表。
        if (!store.paired() || currentSessionId.isEmpty()) {
            refreshFiles("");
            return;
        }
        api.get(baseUrl(), "/api/session?id=" + Api.urlEncode(currentSessionId), store.token(), result -> {
            if (destroyed || !onFilePage) return;
            if (result.ok && result.value != null) {
                sessionFiles.clear();
                JSONArray fileArray = result.value.optJSONArray("files");
                if (fileArray != null) {
                    for (int i = 0; i < fileArray.length(); i++) {
                        Api.FileEntry entry = Api.FileEntry.from(fileArray.optJSONObject(i));
                        if (entry != null) sessionFiles.add(entry);
                    }
                }
            }
            refreshFiles("");
        });
    }

    private void refreshFiles(String hint) {
        WatchUi.Page page = ui.page();
        ui.heading(page, "文件", currentSessionTitle.isEmpty() ? "" : clipLine(currentSessionTitle, 12));
        if (!hint.isEmpty()) ui.add(page, ui.text(hint, 11, WatchUi.MUTED), 0, 8);

        if (sessionFiles.isEmpty()) {
            ui.add(page, ui.text("这次会话里还没有出现文件。", 11, WatchUi.MUTED), 0, 10);
        } else {
            for (final Api.FileEntry file : sessionFiles) {
                LinearLayout card = ui.card();
                card.addView(ui.text(file.name, 12, WatchUi.FG));
                String meta = file.kindText() + (file.size > 0 ? " · " + formatSize(file.size) : "");
                card.addView(ui.text(meta, 10, WatchUi.MUTED));
                card.setOnClickListener(v -> openFile(file));
                card.setFocusable(true);
                card.setClickable(true);
                ui.add(page, card, 0, 6);
            }
        }
        ui.add(page, ui.button("返回", false, this::backToSessionFromFiles), 6, 0);
        page.setOnSwipeRight(this::backToSessionFromFiles);
        render(page);
    }

    /** 从文件页回到会话页：必须恢复 onSessionPage，否则会话页的静默刷新会全部被丢弃。 */
    private void backToSessionFromFiles() {
        onFilePage = false;
        editing = false;
        onSessionPage = true;
        renderSession("");
        loadSession(currentSessionId, false);
    }

    /** 打开一个文件并渲染其内容。 */
    private void openFile(final Api.FileEntry file) {
        WatchUi.Page page = ui.page();
        ui.heading(page, clipLine(file.name, 16), "正在读取…");
        render(page);

        api.get(baseUrl(), "/api/file?session=" + Api.urlEncode(currentSessionId)
                + "&path=" + Api.urlEncode(file.path), store.token(), result -> {
                    if (destroyed || !onFilePage) return;
                    if (!result.ok) {
                        WatchUi.Page failed = ui.page();
                        ui.heading(failed, clipLine(file.name, 16), "读取失败");
                        ui.add(failed, ui.text(result.error, 11, WatchUi.DANGER), 0, 8);
                        ui.add(failed, ui.button("返回", false, this::showFileList), 4, 0);
                        render(failed);
                        return;
                    }
                    showFileContent(file, result.value);
                });
    }

    /** 按文件类型选渲染器：markdown 走 Markdown，代码走 CodeView，纯文本原样。 */
    private void showFileContent(Api.FileEntry file, JSONObject value) {
        String kind = Api.text(value, "kind");
        String language = Api.text(value, "language");
        String text = Api.text(value, "text");
        boolean truncated = value != null && value.optBoolean("truncated", false);

        WatchUi.Page page = ui.page();
        String subtitle = language.isEmpty() ? file.kindText() : language;
        ui.heading(page, clipLine(file.name, 16), subtitle);

        if (truncated) {
            ui.add(page, ui.text("文件较长，只显示前一部分", 10, WatchUi.WARN), 0, 6);
        }

        TextView view = new TextView(this);
        view.setTextSize(11);
        view.setLineSpacing(ui.dp(2), 1f);
        if ("markdown".equals(kind)) {
            // md 用 Markdown 渲染：标题、列表、代码块、链接才有结构感。
            view.setText(Markdown.render(text, WatchUi.FG, WatchUi.ACCENT, WatchUi.MUTED, WatchUi.SURFACE_HI));
        } else if ("code".equals(kind)) {
            // 代码用带行号与高亮的渲染器：缩进与行号对读代码是刚需。
            view.setText(CodeView.render(text, WatchUi.FG, WatchUi.MUTED, WatchUi.OK,
                    WatchUi.ACCENT, WatchUi.WARN, WatchUi.SURFACE_HI, 1));
            // 代码不能自动折行：折行后缩进层级全乱，改为横向滚动由外层容器承担。
            view.setHorizontallyScrolling(true);
        } else {
            view.setText(CodeView.plain(text, WatchUi.FG, WatchUi.SURFACE_HI));
        }
        view.setTextColor(WatchUi.FG);
        ui.add(page, view, 0, 8);

        ui.add(page, ui.button("返回文件列表", false, this::showFileList), 4, 4);
        ui.add(page, ui.button("返回会话", true, this::backToSessionFromFiles), 0, 0);
        page.setOnSwipeRight(this::showFileList);
        render(page);
    }

    private static String formatSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return (bytes / 1024) + " KB";
        return String.format(java.util.Locale.US, "%.1f MB", bytes / 1024.0 / 1024.0);
    }


    /** 步骤小标题：区分「你」和「AI」，并标出步号。 */
    private TextView stepLabel(Api.Step step, int index) {
        boolean user = "user".equals(step.role);
        TextView label = ui.text((user ? "你" : "AI") + " · 第 " + index + " 步", 10,
                user ? WatchUi.ACCENT : WatchUi.MUTED);
        return label;
    }

    private String statusMark(Api.Step step) {
        if ("running".equals(step.status)) return "进行中";
        if (step.isError || "error".equals(step.status)) return "失败";
        return "完成";
    }

    private int statusColor(Api.Step step) {
        if ("running".equals(step.status)) return WatchUi.WARN;
        if (step.isError || "error".equals(step.status)) return WatchUi.DANGER;
        return WatchUi.OK;
    }

    /** 只看对话（不显示工具步骤）。 */
    private void renderMessagesOnly(LinearLayout container) {
        if (messages.isEmpty()) {
            container.addView(ui.text("还没有对话", 12, WatchUi.MUTED));
            return;
        }
        for (Api.Message message : messages) {
            if (message.text.trim().isEmpty() && message.files.isEmpty()) continue;
            Api.Step step = new Api.Step();
            step.files.addAll(message.files);
            step.role = message.role;
            step.text = message.text;
            addTo(container, messageBubble(step), 0, 6);
        }
    }

    /** 往前翻一页历史。 */
    private void loadOlder() {
        if (currentBeforeSeq <= 1) {
            renderSession("已经是最早的内容了");
            return;
        }
        long through = currentBeforeSeq - 1;
        renderSession("正在读取更早的内容…");
        api.get(baseUrl(),
                "/api/session?id=" + Api.urlEncode(currentSessionId) + "&through=" + through,
                store.token(), result -> {
                    if (destroyed || !onSessionPage) return;
                    if (!result.ok) {
                        renderSession("读取失败：" + result.error);
                        return;
                    }
                    List<Api.Step> older = Api.parseSteps(result.value);
                    if (older.isEmpty()) {
                        currentHasMore = false;
                        renderSession("已经是最早的内容了");
                        return;
                    }
                    // 把更早的步骤接到当前列表前面，用户往回翻就能看到。
                    List<Api.Step> merged = new ArrayList<>(older);
                    merged.addAll(steps);
                    steps.clear();
                    steps.addAll(merged);
                    currentBeforeSeq = result.value.optLong("beforeSeq", 0L);
                    currentHasMore = result.value.optBoolean("hasMore", false);
                    lastContentSignature = 0;
                    renderSession("已载入更早的 " + older.size() + " 个步骤");
                });
    }

    /** 返回时把内容指纹清掉，强制下次进入重新渲染。 */
    private void backToList() {
        // 从子任务对话返回时回到子任务列表，而不是项目列表——否则用户点进一个
        // 子任务看两眼，就被扔回了项目首屏，还得重新找回来。
        if ("subagents".equals(sessionReturnTo)) {
            sessionReturnTo = "";
            onSessionPage = false;
            editing = false;
            refresh.removeCallbacks(sessionTicker);
            showSubagentList(subagentParentId, subagentParentTitle);
            return;
        }
        onSessionPage = false;
        editing = false;
        returningFromSession = true;
        lastContentSignature = 0;
        refresh.removeCallbacks(sessionTicker);
        store.setLastSession("", "");
        showSessionList();
    }

    // ---------------------------------------------------------- 用量与模型

    private boolean timelineLoaded;
    private int timelineFilter;
    private boolean timelineReports;
    private String timelineTree;
    private final java.util.Set<String> foldedTasks = new java.util.HashSet<>();

    private void showTimeline() {
        editing = true;
        resetScroll();
        timelineLoaded = false;
        timelineFilter = 0;
        timelineReports = false;
        timelineTree = "";
        foldedTasks.clear();
        drawTimeline(null, "正在读取时间线…");
        fetchTimeline(currentPage, currentSessionId);
    }

    private void fetchTimeline(WatchUi.Page origin, String session) {
        if (destroyed || !editing || currentPage != origin || !session.equals(currentSessionId)) return;
        api.get(baseUrl(), "/api/timeline?id=" + Api.urlEncode(session), store.token(), result -> {
            if (destroyed || !editing || currentPage != origin || !session.equals(currentSessionId)) return;
            if (menuOverlay == null && (!timelineLoaded || !recentlyTouched())) {
                if (result.ok) {
                    timelineLoaded = true;
                    drawTimeline(result.value.optJSONObject("timeline"), "");
                } else if (!timelineLoaded) drawTimeline(null, result.error + " · 正在重试");
                else showToast(result.error);
            }
            WatchUi.Page next = currentPage;
            refresh.postDelayed(() -> fetchTimeline(next, session), 6000);
        });
    }

    private void drawTimeline(JSONObject view, String hint) {
        WatchUi.Page page = ui.page();
        ui.heading(page, "时间线", clipLine(currentSessionTitle, 18));
        JSONArray trees = view == null ? null : view.optJSONArray("trees");
        JSONArray reports = view == null ? null : view.optJSONArray("reports");
        int count = reports == null ? 0 : reports.length();
        if (!hint.isEmpty()) ui.add(page, ui.text(hint, 12, WatchUi.MUTED), 0, 6);
        Runnable redraw = () -> {
            drawTimeline(view, "");
            WatchUi.Page next = currentPage;
            String id = currentSessionId;
            refresh.postDelayed(() -> fetchTimeline(next, id), 6000);
        };
        if (count > 0) ui.add(page, ui.button(timelineReports ? "返回任务" : "时间脉络 · " + count,
                false, () -> { timelineReports = !timelineReports; resetScroll(); redraw.run(); }), 0, 6);
        if (timelineReports && count > 0) {
            for (int i = count - 1; i >= 0; i--) {
                JSONObject report = reports.optJSONObject(i);
                if (report == null) continue;
                JSONObject summary = report.optJSONObject("summary");
                if (summary == null) continue;
                long at = report.optLong("createdAt", report.optLong("end"));
                LinearLayout card = ui.card();
                card.addView(ui.text(at > 0 ? android.text.format.DateFormat.format("MM-dd HH:mm", at).toString()
                        : "阶段 " + (i + 1), 12, WatchUi.ACCENT));
                reportLines(card, summary, "progress", "进展");
                reportLines(card, summary, "uncertainties", "待确认");
                reportLines(card, summary, "userActions", "待操作");
                ui.add(page, card, 0, 7);
            }
        } else if (trees != null && trees.length() > 0) {
            String selected = timelineTree.isEmpty() ? view.optString("activeTreeId") : timelineTree;
            int index = trees.length() - 1;
            for (int i = 0; i < trees.length(); i++) {
                JSONObject item = trees.optJSONObject(i);
                if (item != null && selected.equals(item.optString("id"))) index = i;
            }
            JSONObject tree = trees.optJSONObject(index);
            if (tree != null) {
                Timeline root = Timeline.tree(tree);
                LinearLayout card = ui.card();
                card.addView(ui.text(tree.optString("title"), 14, WatchUi.FG));
                card.addView(ui.text(root.label() + " · " + root.percent() + " · " + root.done + "/" + root.total, 12, WatchUi.ACCENT));
                android.widget.ProgressBar bar = new android.widget.ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
                bar.setMax(10000);
                bar.setProgress((int)Math.round(root.progress * 10000));
                card.addView(bar);
                long start = tree.optLong("createdAt");
                long elapsed = (root.done == root.total ? tree.optLong("lastTaskUpdate", start) : System.currentTimeMillis()) - start;
                if (start > 0 && elapsed > 0) card.addView(ui.text("已用 " + formatDuration(elapsed), 11, WatchUi.MUTED));
                long left = root.remaining;
                if (left < 0 && root.progress > 0 && start > 0 && root.active > 0)
                    left = Math.round(elapsed * (1 - root.progress) / root.progress);
                if (left > 0) card.addView(ui.text("预计剩余 " + formatDuration(left) + " · "
                        + android.text.format.DateFormat.format("HH:mm", System.currentTimeMillis() + left) + " 完成", 11, WatchUi.MUTED));
                ui.add(page, card, 0, 6);
                if (trees.length() > 1) {
                    int next = (index + 1) % trees.length();
                    ui.add(page, ui.button("切换任务 " + (index + 1) + "/" + trees.length(), false, () -> {
                        timelineTree = trees.optJSONObject(next).optString("id");
                        foldedTasks.clear();
                        redraw.run();
                    }), 0, 5);
                }
                String[] filters = {"全部 " + root.total, "未完成 " + (root.total - root.done), "进行中 " + root.active};
                ui.add(page, ui.button(filters[timelineFilter] + "  ⇄", false, () -> {
                    timelineFilter = (timelineFilter + 1) % 3;
                    redraw.run();
                }), 0, 6);
                if (count > 0 && reports.optJSONObject(count - 1) != null) {
                    JSONObject summary = reports.optJSONObject(count - 1).optJSONObject("summary");
                    if (summary != null) reportLines(page.content, summary, "userActions", "待操作");
                }
                if (currentAsk != null) ui.add(page, ui.button("待操作 · 返回会话回答", true, this::returnToSessionFromOptions), 0, 6);
                for (Timeline child : root.children) timelineRow(page, child, 0, redraw);
                if (!root.matches(timelineFilter)) ui.add(page, ui.text("没有符合条件的任务", 11, WatchUi.MUTED), 0, 6);
            }
        } else if (hint.isEmpty()) ui.add(page, ui.text("当前会话没有任务时间线", 12, WatchUi.MUTED), 0, 6);
        bindSessionOptionSwipe(page);
        render(page);
    }

    private void reportLines(LinearLayout box, JSONObject report, String key, String title) {
        JSONArray lines = report.optJSONArray(key);
        if (lines == null || lines.length() == 0) return;
        box.addView(ui.text(title, 12, "userActions".equals(key) ? WatchUi.WARN : WatchUi.ACCENT));
        for (int i = 0; i < lines.length(); i++) box.addView(ui.text(lines.optString(i), 11, WatchUi.FG));
    }

    private void timelineRow(WatchUi.Page page, Timeline node, int depth, Runnable redraw) {
        if (!node.matches(timelineFilter)) return;
        JSONObject data = node.data;
        String id = data.optString("id");
        boolean branch = !node.children.isEmpty();
        boolean folded = foldedTasks.contains(id);
        LinearLayout card = ui.card();
        String lead = depth == 0 ? "" : "└ ";
        card.addView(ui.text(lead + data.optString("title") + (branch ? folded ? " ▸" : " ▾" : ""), 12, WatchUi.FG));
        card.addView(ui.text(node.label() + " · " + node.percent() + (branch ? " · " + node.done + "/" + node.total : ""),
                11, node.active > 0 ? WatchUi.ACCENT : "blocked".equals(node.state) ? WatchUi.WARN : WatchUi.MUTED));
        String note = data.optString("note");
        if (!note.isEmpty()) card.addView(ui.text(note, 11, WatchUi.MUTED));
        if (!branch && folded) for (String key : new String[]{"description", "details"}) {
            String text = data.optString(key);
            if (!text.isEmpty()) card.addView(ui.text(text, 11, WatchUi.FG));
        }
        card.setOnClickListener(v -> {
            if (folded) foldedTasks.remove(id); else foldedTasks.add(id);
            redraw.run();
        });
        ui.add(page, card, 0, 5);
        if (!folded) for (Timeline child : node.children) timelineRow(page, child, depth + 1, redraw);
    }

    private void showContext() {
        editing = true;
        resetScroll();
        WatchUi.Page page = ui.page();
        ui.heading(page, "上下文", clipLine(currentSessionTitle, 18));
        if (usage != null && usage.contextWindow > 0) {
            LinearLayout card = ui.card();
            card.addView(ui.text("占用 " + usage.percent + "%", 14, WatchUi.ACCENT));
            card.addView(usageRow("已用", formatTokens(usage.pressureTokens)));
            card.addView(usageRow("可用", formatTokens(Math.max(0, usage.contextWindow - usage.pressureTokens))));
            card.addView(usageRow("容量", formatTokens(usage.contextWindow)));
            card.addView(usageRow("系统提示", formatTokens(usage.systemTokens)));
            card.addView(usageRow("工具定义", formatTokens(usage.toolsTokens)));
            card.addView(usageRow("对话消息", formatTokens(usage.messageTokens)));
            ui.add(page, card, 0, 8);
        } else ui.add(page, ui.text("电脑尚未返回上下文用量", 11, WatchUi.MUTED), 0, 8);
        java.util.Set<String> paths = new java.util.LinkedHashSet<>();
        for (Api.FileEntry file : sessionFiles) paths.add(file.path);
        for (Api.Step step : steps) paths.addAll(step.files);
        paths.remove("");
        ui.add(page, ui.text("相关文件 · " + paths.size(), 12, WatchUi.ACCENT), 0, 5);
        for (String path : paths) ui.add(page, ui.button(new java.io.File(path.replace('\\','/')).getName(),
                false, () -> openLink(path)), 0, 4);
        ui.add(page, ui.text("可见历史 · 最近在前", 12, WatchUi.ACCENT), 6, 4);
        ui.add(page, ui.text("仅列出已加载的内容，模型实际收到的历史可能经过压缩。", 10, WatchUi.MUTED), 0, 5);
        for (int i = messages.size() - 1; i >= 0; i--) {
            Api.Message message = messages.get(i);
            if (message.text.trim().isEmpty()) continue;
            String who = "user".equals(message.role) ? "你" : "AI";
            TextView row = ui.text(who + " · " + cut(message.text, 90), 12, WatchUi.FG);
            row.setOnClickListener(v -> {
                boolean expand = row.getTag() == null;
                row.setTag(expand ? Boolean.TRUE : null);
                row.setText(who + " · " + (expand ? message.text : cut(message.text, 90)));
            });
            ui.add(page, row, 3, 7);
        }
        bindSessionOptionSwipe(page);
        render(page);
    }

    private void showUsage() {
        onSessionPage = true;
        editing = true;
        WatchUi.Page page = ui.page();
        ui.heading(page, "用量", currentSessionTitle);

        if (usage == null) {
            ui.add(page, ui.text("还没有用量数据（本会话尚未产生回复）", 12, WatchUi.MUTED), 0, 10);
        } else {
            LinearLayout tokens = ui.card();
            tokens.addView(ui.text("Token 消耗", 12, WatchUi.ACCENT));
            tokens.addView(usageRow("输入（未命中缓存）", formatTokens(usage.inputTokens)));
            tokens.addView(usageRow("输出", formatTokens(usage.outputTokens)));
            tokens.addView(usageRow("缓存读取", formatTokens(usage.cacheReadTokens)));
            if (usage.cacheWriteTokens > 0) {
                tokens.addView(usageRow("缓存写入", formatTokens(usage.cacheWriteTokens)));
            }
            ui.add(page, tokens, 0, 9);

            LinearLayout context = ui.card();
            context.addView(ui.text("上下文占用", 12, WatchUi.ACCENT));
            context.addView(usageRow("已使用", formatTokens(usage.pressureTokens) + " / " + formatTokens(usage.contextWindow)));
            context.addView(usageRow("占比", usage.percent + "%"));
            context.addView(usageRow("系统提示", formatTokens(usage.systemTokens)));
            context.addView(usageRow("工具定义", formatTokens(usage.toolsTokens)));
            context.addView(usageRow("对话消息", formatTokens(usage.messageTokens)));
            ui.add(page, context, 0, 9);

            LinearLayout speed = ui.card();
            speed.addView(ui.text("运行统计", 12, WatchUi.ACCENT));
            speed.addView(usageRow("轮次 / 步数", usage.turns + " / " + usage.steps));
            speed.addView(usageRow("模型耗时", formatDuration(usage.llmMs)));
            speed.addView(usageRow("工具耗时", formatDuration(usage.toolMs)));
            speed.addView(usageRow("首字延迟", formatDuration(usage.ttftMs)));
            if (!usage.model.isEmpty()) {
                speed.addView(usageRow("模型", usage.provider + "/" + usage.model));
            }
            if (!usage.effort.isEmpty()) {
                speed.addView(usageRow("推理强度", effortName(usage.effort)));
            }
            ui.add(page, speed, 0, 9);
        }

        ui.add(page, ui.button("返回会话", true, () -> {
            editing = false;
            renderSession("");
        }), 0, 0);
        bindSessionOptionSwipe(page);
        render(page);
    }

    /** 用量表里的一行：左标签右数值。 */
    private View usageRow(String label, String value) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, ui.dp(4), 0, 0);
        TextView left = ui.text(label, 11, WatchUi.MUTED);
        row.addView(left, new LinearLayout.LayoutParams(0, -2, 1f));
        TextView right = ui.text(value, 11, WatchUi.FG);
        row.addView(right, new LinearLayout.LayoutParams(-2, -2));
        return row;
    }

    /** 大数字用 k/M 简写，手表上放不下完整数字。 */
    static String formatTokens(long value) {
        if (value < 1000) return String.valueOf(value);
        if (value < 1_000_000) {
            double k = value / 1000.0;
            return (k >= 100 ? String.valueOf(Math.round(k)) : String.format(java.util.Locale.US, "%.1f", k)) + "k";
        }
        double m = value / 1_000_000.0;
        return String.format(java.util.Locale.US, "%.2f", m) + "M";
    }

    /** 毫秒转「1.2 秒」「3 分 5 秒」这类可读形式。 */
    static String formatDuration(long ms) {
        if (ms <= 0) return "—";
        if (ms < 1000) return ms + " 毫秒";
        if (ms < 60_000) return String.format(java.util.Locale.US, "%.1f", ms / 1000.0) + " 秒";
        long totalSeconds = Math.round(ms / 1000.0);
        return (totalSeconds / 60) + " 分 " + (totalSeconds % 60) + " 秒";
    }

    /** 推理档位的中文名。 */
    static String effortName(String effort) {
        switch (effort) {
            case "off": return "关闭";
            case "low": return "低";
            case "medium": return "中";
            case "high": return "高";
            case "xhigh": return "很高";
            case "max": return "最高";
            default: return effort;
        }
    }

    /** 模型选择页：先显示当前模型，再选供应商、模型，最后选推理档位。 */
    private void showModelPicker() {
        onSessionPage = true;
        editing = true;
        modelProviders.clear();
        modelDefault = null;
        renderModelLoading();
        final WatchUi.Page loadingPage = currentPage;
        api.get(baseUrl(), "/api/models", store.token(), result -> {
            if (destroyed || currentPage != loadingPage) return;
            if (!result.ok) {
                renderModelError(result.error);
                return;
            }
            modelProviders.addAll(Api.parseModels(result.value));
            modelDefault = Api.parseModelDefault(result.value);
            if (modelProviders.isEmpty()) {
                renderModelError("电脑上没有可用的模型");
                return;
            }
            renderProviderPicker(0);
        });
    }

    private final List<Api.ProviderInfo> modelProviders = new ArrayList<>();

    /** 目录里的默认选择；会话尚无用量时充当「当前模型」。 */
    private Api.ModelChoice modelDefault;

    /**
     * 当前生效的模型（供应商、模型名、推理强度）。
     *
     * 优先用会话用量——它是这个会话真正在跑的模型；会话还没有回复时用量是空的，
     * 这时才退回目录里的默认值。两者都不能凭空捏造，否则会显示一个并不生效的模型。
     */
    private Api.ModelChoice currentChoice() {
        Api.ModelChoice choice = new Api.ModelChoice();
        if (usage != null && !usage.model.isEmpty()) {
            choice.provider = usage.provider;
            choice.model = usage.model;
            choice.effort = usage.effort;
            return choice;
        }
        // 会话列表的摘要里也带模型，进入会话后先于用量到位。
        for (Api.Session session : sessions) {
            if (session.id.equals(currentSessionId) && !session.model.isEmpty()) {
                choice.provider = session.provider;
                choice.model = session.model;
                choice.effort = session.effort;
                return choice;
            }
        }
        return modelDefault == null ? choice : modelDefault;
    }

    /** 「供应商/模型」的展示形态；缺供应商时只给模型名。 */
    private static String choiceName(Api.ModelChoice choice) {
        if (choice.model.isEmpty()) return "未知";
        return choice.provider.isEmpty() ? choice.model : choice.provider + "/" + choice.model;
    }

    /** 当前模型的展示名：优先用目录里的可读名，找不到就用 id。 */
    private String choiceDisplayName(Api.ModelChoice choice) {
        for (Api.ProviderInfo provider : modelProviders) {
            for (Api.ModelInfo model : provider.models) {
                if (model.id.equals(choice.model)) {
                    return model.name.isEmpty() ? choice.model : model.name;
                }
            }
        }
        return choice.model.isEmpty() ? "未知" : choice.model;
    }

    private void renderModelLoading() {
        WatchUi.Page page = ui.page();
        ui.heading(page, "选择模型", "正在读取…");
        ui.add(page, ui.text("从电脑获取可用模型列表", 12, WatchUi.MUTED), 0, 0);
        bindSessionOptionSwipe(page);
        render(page);
    }

    private void renderModelError(String error) {
        WatchUi.Page page = ui.page();
        ui.heading(page, "选择模型", "");
        ui.add(page, ui.text(error, 13, WatchUi.DANGER), 0, 12);
        ui.add(page, ui.button("返回会话", true, () -> {
            editing = false;
            renderSession("");
        }), 0, 0);
        bindSessionOptionSwipe(page);
        render(page);
    }

    /** 第一步：先说明当前模型，再列出供应商。 */
    private void renderProviderPicker(int scrollTo) {
        WatchUi.Page page = ui.page();
        Api.ModelChoice current = currentChoice();
        ui.heading(page, "选择模型", "当前：" + choiceDisplayName(current));
        ui.add(page, currentModelCard(current), 0, 10);
        ui.add(page, ui.text("第 1 步：选供应商", 11, WatchUi.ACCENT), 0, 5);
        for (Api.ProviderInfo provider : modelProviders) {
            String subtitle = provider.models.size() + " 个模型";
            if (provider.provider.equals(current.provider)) subtitle = "当前 · " + subtitle;
            ui.add(page, ui.row(provider.name, subtitle, () -> renderModelList(provider, 0)), 0, 7);
        }
        ui.add(page, ui.button("返回会话", false, () -> {
            editing = false;
            renderSession("");
        }), 4, 0);
        bindSessionOptionSwipe(page);
        render(page);
        page.scroll.post(() -> page.scroll.scrollTo(0, scrollTo));
    }

    /** 当前模型卡片：模型名、所属供应商与推理强度。 */
    private View currentModelCard(Api.ModelChoice current) {
        LinearLayout card = ui.card();
        card.addView(ui.text("当前模型", 11, WatchUi.ACCENT));
        TextView name = ui.text(choiceDisplayName(current), 14, WatchUi.FG);
        name.setPadding(0, ui.dp(5), 0, 0);
        card.addView(name);
        StringBuilder sub = new StringBuilder(choiceName(current));
        if (!current.effort.isEmpty()) sub.append(" · 推理强度 ").append(effortName(current.effort));
        TextView detail = ui.text(sub.toString(), 10, WatchUi.MUTED);
        detail.setPadding(0, ui.dp(4), 0, 0);
        detail.setMaxLines(2);
        card.addView(detail);
        return card;
    }

    /** 第二步：列出该供应商的模型。 */
    private void renderModelList(Api.ProviderInfo provider, int scrollTo) {
        WatchUi.Page page = ui.page();
        Api.ModelChoice current = currentChoice();
        ui.heading(page, provider.name, "第 2 步：选模型");
        for (Api.ModelInfo model : provider.models) {
            String subtitle = model.efforts.isEmpty() ? "" : "推理强度 " + model.efforts.size() + " 档";
            if (model.id.equals(current.model)) subtitle = "当前使用" + (subtitle.isEmpty() ? "" : " · " + subtitle);
            ui.add(page, ui.row(model.name, subtitle, () -> {
                if (model.efforts.isEmpty()) {
                    applyModel(provider.provider, model.id, "");
                } else {
                    renderEffortPicker(provider, model, 0);
                }
            }), 0, 7);
        }
        ui.add(page, ui.button("返回供应商", false, () -> renderProviderPicker(0)), 4, 0);
        bindSessionOptionSwipe(page);
        render(page);
        page.scroll.post(() -> page.scroll.scrollTo(0, scrollTo));
    }

    /** 第三步：选推理档位。 */
    private void renderEffortPicker(Api.ProviderInfo provider, Api.ModelInfo model, int scrollTo) {
        WatchUi.Page page = ui.page();
        Api.ModelChoice current = currentChoice();
        ui.heading(page, model.name, "第 3 步：选推理强度");
        for (String effort : model.efforts) {
            // 只有当前用的就是这个模型时才标「当前」，否则会同时出现好几行「当前」。
            String subtitle = model.id.equals(current.model) && effort.equals(current.effort) ? "当前" : "";
            ui.add(page, ui.row(effortName(effort), subtitle, () -> applyModel(provider.provider, model.id, effort)), 0, 7);
        }
        ui.add(page, ui.button("返回模型", false, () -> renderModelList(provider, 0)), 4, 0);
        bindSessionOptionSwipe(page);
        render(page);
        page.scroll.post(() -> page.scroll.scrollTo(0, scrollTo));
    }

    /** 提交模型切换。 */
    private void applyModel(String provider, String model, String effort) {
        WatchUi.Page page = ui.page();
        ui.heading(page, "切换中…", provider + "/" + model);
        ui.add(page, ui.text("正在通知电脑切换模型", 12, WatchUi.MUTED), 0, 0);
        bindSessionOptionSwipe(page);
        render(page);
        final WatchUi.Page switchingPage = page;

        JSONObject body = new JSONObject();
        try {
            body.put("sessionId", currentSessionId);
            body.put("provider", provider);
            body.put("model", model);
            if (!effort.isEmpty()) body.put("effort", effort);
        } catch (Exception ignored) {
            // 都是字符串，不会失败
        }

        api.post(baseUrl(), "/api/model", store.token(), body, result -> {
            if (destroyed || currentPage != switchingPage) return;
            if (!result.ok) {
                WatchUi.Page failed = ui.page();
                ui.heading(failed, "切换失败", "");
                ui.add(failed, ui.text(result.error, 12, WatchUi.DANGER), 0, 12);
                ui.add(failed, ui.button("返回会话", true, () -> {
                    editing = false;
                    renderSession("");
                }), 0, 0);
                bindSessionOptionSwipe(failed);
                render(failed);
                return;
            }
            // 本地立刻反映新模型，随后拉一次会话以同步用量里的模型信息。
            String newProvider = result.value.optString("provider", provider);
            String newModel = result.value.optString("model", model);
            String newEffort = result.value.optString("effort", effort);
            if (usage != null) {
                usage.provider = newProvider;
                usage.model = newModel;
                usage.effort = newEffort;
            }
            // 会话还没产生回复时用量是空的；不补一份选择记录，返回模型页仍会显示旧模型。
            Api.ModelChoice choice = new Api.ModelChoice();
            choice.provider = newProvider;
            choice.model = newModel;
            choice.effort = newEffort;
            modelDefault = choice;
            for (Api.Session session : sessions) {
                if (session.id.equals(currentSessionId)) {
                    session.provider = newProvider;
                    session.model = newModel;
                    session.effort = newEffort;
                }
            }
            editing = false;
            lastContentSignature = 0;
            renderSession("已切换到 " + newModel);
            loadSession(currentSessionId, true);
        });
    }

    private void cancelRun() {
        JSONObject body = new JSONObject();
        try {
            body.put("sessionId", currentSessionId);
        } catch (Exception ignored) {
            // 不会失败
        }
        api.post(baseUrl(), "/api/cancel", store.token(), body, result -> {
            if (destroyed) return;
            if (!result.ok) {
                renderSession("停止失败：" + result.error);
                return;
            }
            renderSession("已请求停止");
            loadSession(currentSessionId, false);
        });
    }

    // -------------------------------------------------------------- 发送消息

    private void showCompose() {
        onSessionPage = true;
        editing = true;
        WatchUi.Page page = ui.page();
        ui.heading(page, "发消息", currentSessionTitle);

        final EditText input = new EditText(this);
        input.setHint("输入内容…");
        input.setTextSize(14);
        input.setTextColor(WatchUi.FG);
        input.setHintTextColor(WatchUi.MUTED);
        input.setMinLines(3);
        input.setMaxLines(8);
        input.setGravity(Gravity.TOP | Gravity.START);
        input.setBackground(ui.surface(WatchUi.SURFACE, 14));
        input.setPadding(ui.dp(10), ui.dp(9), ui.dp(10), ui.dp(9));
        input.setImeOptions(EditorInfo.IME_ACTION_SEND);
        ui.add(page, input, 0, 9);

        final TextView status = ui.text("", 12, WatchUi.WARN);
        ui.add(page, status, 0, 4);
        final String session = currentSessionId;
        final JSONObject draft = new JSONObject();
        Runnable send = () -> {
            String text = input.getText().toString().trim();
            if (text.isEmpty() || !input.isEnabled() || currentPage != page) return;
            try {
                if (!text.equals(draft.optString("text"))) {
                    draft.put("requestId", java.util.UUID.randomUUID().toString());
                    draft.put("sessionId", session);
                    draft.put("parentId", currentParent);
                    draft.put("subagentMode", currentChildMode);
                    draft.put("text", text);
                    boolean steer = remoteBridge == null ? currentRunning : remoteBridge.feed.running(session, currentRunning);
                    draft.put("mode", steer ? "steer" : "queue");
                }
            } catch (Exception error) { status.setText("无法准备消息"); return; }
            input.setEnabled(false);
            status.setText("steer".equals(draft.optString("mode")) ? "正在插话…" : "正在发送…");
            api.post(baseUrl(), "/api/send", store.token(), draft, result -> {
                if (destroyed || currentPage != page || !session.equals(currentSessionId)) return;
                if (!result.ok) {
                    input.setEnabled(true);
                    status.setText(result.error + " · 原文已保留，可重试");
                    return;
                }
                editing = false;
                autoScrollToBottom = true;
                renderSession("已提交，正在同步…");
                loadSession(session, false);
            });
        };
        input.setOnEditorActionListener((v, action, event) -> {
            if (action != EditorInfo.IME_ACTION_SEND) return false;
            send.run();
            return true;
        });
        ui.add(page, ui.button("发送", true, send), 0, 7);
        Runnable cancel = () -> {
            if (!input.isEnabled()) return;
            editing = false;
            renderSession("");
            loadSession(session, true);
        };
        ui.add(page, ui.button("取消", false, cancel), 0, 0);
        page.setOnSwipeRight(cancel);
        resetScroll();
        render(page);
        input.requestFocus();
        input.postDelayed(() -> {
            InputMethodManager manager = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
            if (manager != null) manager.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT);
        }, 250);
    }



    // -------------------------------------------------------------- 回答问题

    private void showQuestion(Api.Ask ask) {
        if (ask == null || ask.questions.isEmpty()) {
            showSessionList();
            return;
        }
        currentAsk = ask;
        onSessionPage = true;
        // 答题期间必须暂停会话页的自动刷新：否则每 4 秒重建一次整屏，
        // 用户刚点开的选项列表会被立刻换回会话页，根本来不及选。
        editing = true;
        renderQuestionPage(ask, 0, new ArrayList<>(), null);
    }

    /**
     * 渲染问题页。
     *
     * 一个 callId 下可能有多个小问，而 DSH 要求「一次提交必须覆盖全部小问」，
     * 所以这里用小步进：一次显示一个问题，最后一个确认后一次性提交。
     * @param index 当前问题下标
     * @param chosen 已选中的答案（与下标对齐，元素为已选标签列表）
     */
    private void renderQuestionPage(final Api.Ask ask, final int index, final List<List<String>> chosen, String hint) {
        WatchUi.Page page = ui.page();
        Api.Question question = ask.questions.get(index);
        String title = question.header.isEmpty() ? "第 " + (index + 1) + " 个问题" : question.header;
        ui.heading(page, title, ask.questions.size() > 1 ? "第 " + (index + 1) + "/" + ask.questions.size() + " 问" : ask.sessionTitle);

        if (hint != null && !hint.isEmpty()) {
            ui.add(page, ui.text(hint, 12, WatchUi.WARN), 0, 8);
        }

        ui.add(page, ui.text(question.question, 13, WatchUi.FG), 0, 10);

        if (question.options.isEmpty()) {
            ui.add(page, ui.text("这个问题没有预设选项，需要打字回答。", 12, WatchUi.MUTED), 0, 9);
            ui.add(page, ui.button("打字回答", true, () -> showCustomAnswer(ask, index, chosen, "")), 0, 7);
            ui.add(page, ui.button("返回", false, () -> showSession(ask.sessionId)), 0, 0);
            render(page);
            return;
        }

        final List<String> picked = index < chosen.size() ? chosen.get(index) : new ArrayList<>();
        for (Api.Option option : question.options) {
            boolean selected = picked.contains(option.label);
            String subtitle = option.description;
            if (selected) subtitle = subtitle.isEmpty() ? "已选择" : "已选择 · " + subtitle;
            View row = ui.row(option.label, subtitle, () -> {
                if (question.multiSelect) {
                    if (picked.contains(option.label)) picked.remove(option.label);
                    else picked.add(option.label);
                    renderQuestionPage(ask, index, chosen, null);
                } else {
                    picked.clear();
                    picked.add(option.label);
                    advance(ask, index, chosen, picked);
                }
            });
            if (selected) row.setBackground(ui.surface(WatchUi.SURFACE_HI, 16));
            ui.add(page, row, 0, 7);
        }

        if (question.multiSelect) {
            ui.add(page, ui.button("选好了", true, () -> {
                if (picked.isEmpty()) {
                    renderQuestionPage(ask, index, chosen, "请至少选一项");
                    return;
                }
                advance(ask, index, chosen, picked);
            }), 4, 7);
        }

        ui.add(page, ui.button("打字回答", false, () -> showCustomAnswer(ask, index, chosen, "")), 0, 7);
        ui.add(page, ui.button("返回会话", false, () -> showSession(ask.sessionId)), 0, 0);
        render(page);
    }

    /** 记录当前问题的选择并进入下一问或提交。 */
    private void advance(Api.Ask ask, int index, List<List<String>> chosen, List<String> picked) {
        List<List<String>> next = new ArrayList<>(chosen);
        while (next.size() <= index) next.add(new ArrayList<>());
        next.set(index, new ArrayList<>(picked));
        if (index + 1 < ask.questions.size()) {
            renderQuestionPage(ask, index + 1, next, null);
            return;
        }
        submitAnswers(ask, next);
    }

    /** 用文字作答（选项之外的补充或没有选项时）。 */
    private void showCustomAnswer(final Api.Ask ask, final int index, final List<List<String>> chosen, String preset) {
        onSessionPage = true;
        editing = true;
        WatchUi.Page page = ui.page();
        Api.Question question = ask.questions.get(index);
        ui.heading(page, "打字回答", question.header.isEmpty() ? "" : question.header);

        final EditText input = new EditText(this);
        input.setHint("输入你的回答");
        input.setText(preset);
        input.setTextSize(14);
        input.setTextColor(WatchUi.FG);
        input.setHintTextColor(WatchUi.MUTED);
        input.setMinLines(2);
        input.setMaxLines(6);
        input.setGravity(Gravity.TOP | Gravity.START);
        input.setBackground(ui.surface(WatchUi.SURFACE, 14));
        input.setPadding(ui.dp(10), ui.dp(9), ui.dp(10), ui.dp(9));
        ui.add(page, input, 0, 9);

        ui.add(page, ui.button("提交", true, () -> {
            String value = input.getText().toString().trim();
            if (value.isEmpty()) return;
            editing = false;
            List<List<String>> next = new ArrayList<>(chosen);
            while (next.size() <= index) next.add(new ArrayList<>());
            // 用 custom 表达自由回答；selected 留空时 DSH 会以 custom 为准。
            List<String> picked = new ArrayList<>();
            picked.add("");
            next.set(index, picked);
            customAnswers.put(ask.questions.get(index).id, value);
            if (index + 1 < ask.questions.size()) {
                renderQuestionPage(ask, index + 1, next, null);
                return;
            }
            submitAnswers(ask, next);
        }), 0, 7);

        ui.add(page, ui.button("返回", false, () -> renderQuestionPage(ask, index, chosen, null)), 0, 0);
        render(page);
        input.requestFocus();
        input.postDelayed(() -> {
            InputMethodManager manager = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
            if (manager != null) manager.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT);
        }, 250);
    }

    /** 自由回答的暂存：questionId → 文本。 */
    private final java.util.Map<String, String> customAnswers = new java.util.HashMap<>();

    /** 一次性提交全部小问的答案。 */
    private void submitAnswers(final Api.Ask ask, List<List<String>> chosen) {
        JSONArray answers = new JSONArray();
        try {
            for (int i = 0; i < ask.questions.size(); i++) {
                Api.Question question = ask.questions.get(i);
                List<String> picked = i < chosen.size() ? chosen.get(i) : new ArrayList<>();
                // 选项里混入的空串是「本条为自由回答」的标记。
                boolean custom = picked.contains("");
                JSONObject item = new JSONObject();
                item.put("id", question.id);
                JSONArray selected = new JSONArray();
                if (!custom) {
                    for (String label : picked) selected.put(label);
                }
                item.put("selected", selected);
                if (custom) {
                    String text = customAnswers.get(question.id);
                    if (text != null && !text.isEmpty()) item.put("custom", text);
                }
                answers.put(item);
            }
        } catch (Exception error) {
            renderQuestionPage(ask, 0, chosen, "提交失败：" + error.getMessage());
            return;
        }

        JSONObject body = new JSONObject();
        try {
            body.put("sessionId", ask.sessionId);
            body.put("callId", ask.callId);
            // 前台等待中的提问由中继按 eventId 回填 waterfall 结果，必须原样带回。
            if (!ask.eventId.isEmpty()) body.put("eventId", ask.eventId);
            body.put("answers", answers);
        } catch (Exception ignored) {
            // 不会失败
        }

        WatchUi.Page page = ui.page();
        ui.heading(page, "提交中…", "");
        ui.add(page, ui.text("正在把回答发回电脑", 12, WatchUi.MUTED), 0, 0);
        render(page);

        api.post(baseUrl(), "/api/answer", store.token(), body, result -> {
            if (destroyed) return;
            if (!result.ok) {
                renderQuestionPage(ask, 0, chosen, "提交失败：" + result.error);
                return;
            }
            customAnswers.clear();
            currentAsk = null;
            showSession(ask.sessionId);
        });
    }

    // ---------------------------------------------------------------- 工具

    /** 手表上长文本会拖垮滚动体验，截断并省略（可折行，用于正文）。 */
    private static String cut(String text, int limit) {
        String value = text == null ? "" : text.trim();
        if (value.length() <= limit) return value;
        return value.substring(0, limit) + "\n…（已省略）";
    }

    /**
     * 单行截断（不插入换行，用于标题）。
     *
     * 标题必须保持一行：圆屏可视高度有限，标题折成两行就会把内容区挤掉。
     */
    static String clipLine(String text, int limit) {
        String value = text == null ? "" : text.trim();
        if (value.length() <= limit) return value;
        return value.substring(0, limit) + "…";
    }

    /**
     * 路径只保留最后两段。
     *
     * 手表上放不下 `D:\桌面\项目‘\手表dsh\app\src\main\java\...\MainActivity.java`，
     * 但只留文件名又分不清同名文件，所以保留「父目录/文件名」。
     */
    static String shortPath(String path) {
        if (path == null || path.trim().isEmpty()) return "";
        String normalized = path.replace('/', '\\');
        String[] parts = normalized.split("\\\\");
        List<String> kept = new ArrayList<>();
        for (String part : parts) {
            if (!part.isEmpty()) kept.add(part);
        }
        if (kept.size() <= 2) return normalized;
        return kept.get(kept.size() - 2) + "\\" + kept.get(kept.size() - 1);
    }

    /**
     * 把一段文本里出现的长路径整体压短。
     *
     * 工具参数摘要常是「C:\Users\...\src\main\java\...\MainActivity.java」这种长串，
     * 在 233dp 宽的圆屏上会占满整屏。这里按空白切分，逐段把像路径的部分压成末两段。
     */
    static String shortenPaths(String text) {
        if (text == null || text.isEmpty()) return "";
        String[] words = text.split(" ");
        StringBuilder builder = new StringBuilder();
        for (int i = 0; i < words.length; i++) {
            String word = words[i];
            if (i > 0) builder.append(' ');
            // 只有含反斜杠且足够长的词才当路径处理，避免动到普通文本。
            if (word.length() > 24 && word.indexOf('\\') >= 0) {
                builder.append(shortPath(word));
            } else {
                builder.append(word);
            }
        }
        return builder.toString();
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        // 系统返回键回到会话列表，而不是直接退出应用。
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            if (documents != null) {
                documents.back();
                return true;
            }
            if (onSessionPage) {
                backToList();
                return true;
            }
        }
        return super.onKeyDown(keyCode, event);
    }
}
