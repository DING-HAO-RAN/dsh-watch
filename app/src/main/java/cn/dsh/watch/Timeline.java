package cn.dsh.watch;

import org.json.JSONArray;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Locale;

final class Timeline {
    final JSONObject data;
    final List<Timeline> children = new ArrayList<>();
    int total, done, active;
    double progress;
    long remaining;
    String state;

    private Timeline(JSONObject item) {
        data = item;
        state = item.optString("status", "pending");
    }

    static Timeline tree(JSONObject tree) {
        Timeline root = new Timeline(tree);
        Map<String, Timeline> nodes = new LinkedHashMap<>();
        JSONArray tasks = tree.optJSONArray("tasks");
        if (tasks == null) return root;
        for (int i = 0; i < tasks.length(); i++) {
            JSONObject task = tasks.optJSONObject(i);
            if (task != null && !"retired".equals(task.optString("status")))
                nodes.put(task.optString("id"), new Timeline(task));
        }
        for (Timeline node : nodes.values()) {
            Timeline parent = nodes.get(node.data.optString("parent", ""));
            (parent == null ? root : parent).children.add(node);
        }
        if (!root.children.isEmpty()) root.measure();
        return root;
    }

    private void measure() {
        if (children.isEmpty()) {
            total = 1;
            done = "done".equals(state) ? 1 : 0;
            active = "active".equals(state) ? 1 : 0;
            JSONArray fraction = data.optJSONArray("done");
            progress = done == 1 ? 1 : fraction == null ? 0 :
                    Math.min(1, Math.max(0, fraction.optDouble(0, 0) / Math.max(1, fraction.optDouble(1, 1))));
            remaining = done == 1 ? 0 : data.optLong("remaining", -1);
            return;
        }
        double weights = 0;
        boolean parallel = "parallel".equals(data.optString("mode"));
        boolean blocked = false, paused = false;
        for (Timeline child : children) {
            child.measure();
            double weight = child.data.optDouble("timeShare", 1);
            if (!(weight > 0)) weight = 1;
            weights += weight;
            progress += child.progress * weight;
            total += child.total;
            done += child.done;
            active += child.active;
            blocked |= "blocked".equals(child.state);
            paused |= "paused".equals(child.state);
            if (remaining < 0 || child.remaining < 0) remaining = -1;
            else remaining = parallel ? Math.max(remaining, child.remaining) : remaining + child.remaining;
        }
        progress /= weights;
        state = done == total ? "done" : active > 0 ? "active" : blocked ? "blocked" : paused ? "paused" : "pending";
    }

    boolean matches(int filter) {
        return filter == 0 || (filter == 1 ? done < total : active > 0);
    }

    String percent() { return String.format(Locale.US, "%.2f%%", 100 * progress); }

    String label() {
        switch (state) {
            case "active": return "进行中";
            case "done": return "已完成";
            case "blocked": return "受阻";
            case "paused": return "暂停";
            default: return "待开始";
        }
    }
}
