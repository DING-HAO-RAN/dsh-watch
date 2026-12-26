package cn.dsh.watch;

import cn.dsh.remote.RemoteConnection;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.UUID;

/** 只跟随前台会话。读线程只收帧，不等待 RPC，也不做界面整形。 */
final class SessionFeed {
    interface Listener { void changed(String sessionId, Boolean running); }
    volatile Listener listener;
    private String target = "", stream = "";
    private RemoteConnection owner;
    private Boolean running;
    private JSONObject projection;
    private long cursor = -1, retryAfter;
    private JSONArray records;
    private boolean more;
    private int appended;

    synchronized void select(String sessionId) {
        if (target.equals(sessionId)) return;
        String old = stream;
        RemoteConnection previous = owner;
        target = sessionId;
        reset();
        if (!old.isEmpty()) new Thread(() -> close(previous, old), "session-unfollow").start();
    }

    synchronized void reset() {
        stream = "";
        owner = null;
        running = null;
        projection = null;
        records = null;
        cursor = -1;
        retryAfter = 0;
        notifyAll();
    }

    private static void close(RemoteConnection connection, String id) {
        if (connection == null || !connection.isReady()) return;
        try {
            connection.call("harness.remote.stream.close", new JSONObject().put("streamId", id), 5000);
        } catch (Exception ignored) { }
    }

    synchronized boolean start(RemoteConnection connection, String session, JSONObject address, int limit) {
        if (!target.equals(session) || !stream.isEmpty() || connection == null
                || !connection.isReady() || System.nanoTime() < retryAfter) return false;
        String id = "session-" + UUID.randomUUID();
        owner = connection;
        stream = id;
        new Thread(() -> {
            try {
                JSONObject request = new JSONObject().put("address", address).put("maxMessages", limit);
                JSONObject payload = new JSONObject().put("args", new JSONObject().put("request", request));
                JSONObject params = new JSONObject().put("streamId", id).put("endpoint", "session/follow")
                        .put("payload", payload);
                connection.call("harness.remote.stream.open", params, 24000);
                synchronized (this) { if (stream.equals(id)) return; }
            } catch (Exception error) {
                closed(id);
            }
            close(connection, id);
        }, "session-follow").start();
        return true;
    }

    synchronized void awaitSnapshot(String session) throws InterruptedException {
        long until = System.nanoTime() + 3500000000L;
        while (session.equals(target) && !stream.isEmpty() && cursor < 0) {
            long left = until - System.nanoTime();
            if (left <= 0) return;
            wait(1 + left / 1000000L);
        }
    }

    synchronized boolean hasSnapshot(String session) {
        return session.equals(target) && records != null && cursor >= 0;
    }

    synchronized void closed(String id) {
        if (id.isEmpty() || !id.equals(stream)) return;
        reset();
        retryAfter = System.nanoTime() + 3000000000L;
    }

    synchronized JSONObject projection(String session) {
        return target.equals(session) && records != null && !stream.isEmpty() ? projection : null;
    }

    synchronized void rememberProjection(String session, JSONObject value) {
        if (target.equals(session)) projection = value;
        notifyAll();
    }

    synchronized void status(String session, Boolean active) {
        if (!session.equals(target) || session.isEmpty()) return;
        if (active != null) running = active;
        if (listener != null) listener.changed(session, active);
    }

    synchronized boolean running(String session, boolean fallback) {
        return target.equals(session) && running != null ? running : fallback;
    }

    synchronized boolean frame(String id, JSONObject frame) {
        if (id.isEmpty() || !id.equals(stream)) return false;
        if (frame == null) return true;
        String type = frame.optString("type");
        if ("snapshot".equals(type)) {
            if (frame.optLong("cursor", -1) < cursor) return true;
            cursor = frame.optLong("cursor", -1);
            records = frame.optJSONArray("records");
            JSONObject state = frame.optJSONObject("projections");
            if (state != null && (projection == null || state.optLong("asOfSeq") > projection.optLong("asOfSeq")))
                projection = state;
            more = frame.optBoolean("hasMore");
            appended = 0;
            notifyAll();
            if (frame.has("running")) status(target, frame.optBoolean("running"));
            if (running == null && records != null) {
                for (int i = records.length() - 1; i >= 0; i--) {
                    JSONObject row = records.optJSONObject(i);
                    JSONObject event = row == null ? null : row.optJSONObject("event");
                    if (event == null) continue;
                    String kind = event.optString("type");
                    if ("turn/start".equals(kind) || "turn/end".equals(kind)) {
                        running = "turn/start".equals(kind);
                        break;
                    }
                }
            }
            return true;
        }
        JSONObject event = frame.optJSONObject("event");
        if (event == null) return true;
        long seq = event.optLong("seq", -1);
        if (seq >= 0 && seq <= cursor) return true;
        String kind = event.optString("type");
        JSONObject data = event.optJSONObject("data");
        JSONArray batch = data == null ? null : data.optJSONArray(
                "chunkrow/tool-call-chunks".equals(kind) ? "args" : "texts");
        int count = "chunks".equals(type) && batch != null ? batch.length() : 1;
        if (("event".equals(type) || ("chunks".equals(type) && batch != null)) && count > 0
                && records != null && seq == cursor + 1 && event.optJSONObject("surfaceOp") == null
                && appended < 256) {
            records.put(frame);
            appended++;
        } else {
            // 断序或替换历史时，由下一次分页恢复完整内容。
            records = null;
        }
        cursor = Math.max(cursor, seq + count - 1);
        Boolean active = null;
        if ("turn/start".equals(kind)) active = true;
        if ("turn/end".equals(kind)) active = false;
        status(target, active);
        return true;
    }

    synchronized JSONObject latest(String session, long seq) throws Exception {
        if (!session.equals(target) || stream.isEmpty()) return null;

        if (!session.equals(target) || records == null || cursor < seq || cursor < 0) return null;
        JSONArray copy = new JSONArray();
        for (int i = 0; i < records.length(); i++) copy.put(records.opt(i));
        return new JSONObject().put("records", copy).put("through", cursor).put("hasMore", more);
    }

    synchronized void repair(String session, JSONObject page, long seq) {
        if (!target.equals(session) || stream.isEmpty() || seq < cursor || page.optJSONArray("records") == null) return;
        JSONArray source = page.optJSONArray("records");
        records = new JSONArray();
        for (int i = 0; i < source.length(); i++) records.put(source.opt(i));
        cursor = seq;
        appended = 0;
        more = page.optBoolean("hasMore");
    }
}
