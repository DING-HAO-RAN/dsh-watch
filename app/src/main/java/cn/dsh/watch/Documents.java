package cn.dsh.watch;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.TextView;
import android.view.inputmethod.EditorInfo;
import cn.dsh.remote.Bytes;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.ArrayDeque;
import java.util.Locale;
import java.util.function.Consumer;

final class Documents {
    private final Context context;
    private final WatchUi ui;
    private final Api api;
    private final String session;
    private final SharedPreferences prefs;
    private final Consumer<WatchUi.Page> show;
    private final Runnable exit;
    private final ArrayDeque<JSONObject> history = new ArrayDeque<>();
    private final String key;
    private String directory = "", query = "", file = "";
    private int batch, generation;
    private boolean closed;
    private boolean direct;
    boolean zoomed;

    Documents(Context context, WatchUi ui, Api api, String scope, String session,
              Consumer<WatchUi.Page> show, Runnable exit) {
        this.context = context;
        this.ui = ui;
        this.api = api;
        this.session = session;
        this.show = show;
        this.exit = exit;
        prefs = context.getSharedPreferences("documents", Context.MODE_PRIVATE);
        key = scope + "/recent";
    }

    private WatchUi.Page page(String title, String subtitle) {
        zoomed = false;
        WatchUi.Page page = ui.page();
        page.setOnSwipeRight(this::back);
        ui.heading(page, title, subtitle);
        return page;
    }

    private void button(WatchUi.Page page, String label, Runnable action) {
        ui.add(page, ui.button(label, false, action), 0, 7);
    }

    private JSONObject request(String action, String path, int index, boolean text) {
        try {
            return new JSONObject().put("action", action).put("path", path).put("id", session)
                    .put("page", index).put("query", query).put("text", text);
        } catch (Exception e) { throw new IllegalStateException(e); }
    }

    private void load(JSONObject req, Consumer<JSONObject> done) {
        int ticket = ++generation;
        WatchUi.Page loading = page(file.isEmpty() ? "电脑文档" : name(file),
                file.isEmpty() ? "正在读取目录…" : "正在准备页面，Office 首次转换需要一些时间");
        button(loading, "返回", this::back);
        show.accept(loading);
        api.remoteRequest("POST", "/api/documents", "", req, result -> {
            if (closed || ticket != generation) return;
            String error = result.ok ? result.value.optString("error") : result.error;
            if (error != null && !error.isEmpty()) {
                WatchUi.Page failed = page("读取失败", error);
                button(failed, "重试", () -> load(req, done));
                button(failed, "返回", this::back);
                show.accept(failed);
            } else done.accept(result.value);
        });
    }

    void open() {
        load(request("list", directory, batch, false), this::folder);
    }

    private static String name(String path) {
        int pos = path.lastIndexOf('\\');
        return pos < 0 || pos == path.length()-1 ? path : path.substring(pos+1);
    }

    private JSONArray recent() {
        try { return new JSONArray(prefs.getString(key, "[]")); }
        catch (Exception e) { return new JSONArray(); }
    }

    private void folder(JSONObject data) {
        WatchUi.Page page = page(directory.isEmpty() ? "电脑文档" : name(directory),
                directory.isEmpty() ? "选择磁盘 · 只读" : data.optInt("total") + " 项 · 第 " + (batch+1) + " 页");
        if (!directory.isEmpty()) {
            EditText search = new EditText(context);
            search.setHint("在本目录搜索");
            search.setHintTextColor(WatchUi.MUTED);
            search.setTextColor(WatchUi.FG);
            search.setTextSize(13);
            search.setSingleLine(true);
            search.setText(query);
            search.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
            Runnable filter = () -> { query = search.getText().toString().trim(); batch = 0; open(); };
            search.setOnEditorActionListener((v, action, event) -> { filter.run(); return true; });
            ui.add(page, search, 0, 6);
            button(page, "搜索", filter);
            if (!query.isEmpty()) button(page, "清除筛选", () -> { query = ""; batch = 0; open(); });
        }
        JSONArray entries = data.optJSONArray("entries");
        for (int i=0; entries != null && i<entries.length(); i++) {
            JSONObject item = entries.optJSONObject(i);
            String path = item.optString("path");
            boolean folder = item.optBoolean("folder");
            ui.add(page, ui.row(name(path), folder ? (directory.isEmpty() ? "磁盘" : "文件夹") : "阅读", () -> {
                if (!folder) { select(path); return; }
                history.push(request("list", directory, batch, false));
                directory = path;
                batch = 0;
                query = "";
                open();
            }), 0, 6);
        }
        if (batch > 0) button(page, "上一页", () -> { batch--; open(); });
        if (data.optBoolean("more")) button(page, "下一页", () -> { batch++; open(); });
        if (directory.isEmpty()) {
            JSONArray list = recent();
            if (list.length() > 0) ui.add(page, ui.text("最近阅读", 13, WatchUi.MUTED), 8, 6);
            for (int i=0; i<list.length(); i++) {
                JSONObject entry = list.optJSONObject(i);
                String path = entry.optString("path");
                ui.add(page, ui.row(name(path), "第 " + (entry.optInt("page")+1) + " 页", () -> select(path)), 0, 6);
            }
        }
        button(page, "返回", this::back);
        show.accept(page);
    }

    void preview(String path) {
        direct = true;
        select(path);
    }

    private void select(String path) {
        file = path;
        JSONArray list = recent();
        for (int i=0; i<list.length(); i++) {
            JSONObject entry = list.optJSONObject(i);
            if (path.equals(entry.optString("path"))) {
                read(entry.optInt("page"), entry.optBoolean("text"));
                return;
            }
        }
        read(0, false);
    }

    private void read(int index, boolean text) {
        load(request("read", file, index, text), value -> {
            file = value.optString("path", file);
            int actual = value.optInt("page");
            JSONArray updated = new JSONArray().put(request("read", file, actual, text));
            JSONArray list = recent();
            for (int i=0; i<list.length() && updated.length()<10; i++) {
                JSONObject item = list.optJSONObject(i);
                if (!file.equals(item.optString("path"))) updated.put(item);
            }
            prefs.edit().putString(key, updated.toString()).apply();
            display(value, text);
        });
    }

    private void display(JSONObject value, boolean text) {
        int index = value.optInt("page"), total = value.optInt("pages");
        WatchUi.Page page = page(name(file), (index+1) + " / " + total);
        if (value.optBoolean("dual")) button(page, text ? "看原版" : "文字重排", () -> read(index, !text));
        if (value.has("image")) {
            byte[] bytes = Bytes.unb64u(value.optString("image"));
            Bitmap bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
            if (bitmap == null) {
                ui.add(page, ui.text("图片无法解码", 13, WatchUi.WARN), 0, 8);
            } else {
                HorizontalScrollView scroll = new HorizontalScrollView(context);
                ImageView picture = new ImageView(context);
                picture.setImageBitmap(bitmap);
                picture.setAdjustViewBounds(true);
                scroll.addView(picture);
                ui.add(page, scroll, 0, 8);
                Runnable resize = () -> {
                    int width = scroll.getWidth() * (zoomed ? 3 : 1);
                    picture.setLayoutParams(new android.widget.FrameLayout.LayoutParams(width,
                            Math.max(1, width * bitmap.getHeight() / bitmap.getWidth())));
                };
                scroll.post(resize);
                picture.setOnClickListener(v -> { zoomed = !zoomed; resize.run(); });
                ui.add(page, ui.text("轻点缩放 · 放大后拖动", 11, WatchUi.MUTED), 0, 6);
            }
        } else {
            String body = value.optString("text");
            String lower = file.toLowerCase(Locale.ROOT);
            TextView view = ui.text(body, 14, WatchUi.FG);
            if (lower.endsWith(".md") || lower.endsWith(".markdown"))
                view.setText(Markdown.render(body, WatchUi.FG, WatchUi.ACCENT, WatchUi.MUTED, WatchUi.SURFACE_HI));
            else if (lower.matches(".*\\.(java|js|ts|py|go|c|cpp|cs|json|xml|kt|html|css|sh|ps1|rs|php|sql)$"))
                view.setText(CodeView.render(body, WatchUi.FG, WatchUi.MUTED, WatchUi.OK,
                        WatchUi.ACCENT, WatchUi.WARN, WatchUi.SURFACE_HI, 1));
            ui.add(page, view, 0, 8);
        }
        if (index+1 < total) button(page, "下一页", () -> read(index+1, text));
        if (index > 0) button(page, "上一页", () -> read(index-1, text));
        button(page, direct ? "返回对话" : "返回目录", this::back);
        show.accept(page);
    }

    void back() {
        if (direct) { close(); exit.run(); return; }
        if (!file.isEmpty()) file = "";
        else if (!history.isEmpty()) {
            JSONObject prior = history.pop();
            directory = prior.optString("path");
            batch = prior.optInt("page");
            query = prior.optString("query");
        } else { close(); exit.run(); return; }
        open();
    }

    void close() {
        closed = true;
        api.remoteRequest("POST", "/api/documents", "", request("close", "", 0, false), result -> {});
    }
}
