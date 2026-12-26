package cn.dsh.watch;

import org.json.JSONArray;
import org.json.JSONObject;
import java.net.URLDecoder;
import java.util.LinkedHashSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class FileLinks {
    private FileLinks() {}
    private static final Pattern PATH = Pattern.compile(
            "(?i)https?://[^\\s<>\"，。；、）】\u0060]+|(?:file:///|(?<![a-z0-9])/?[a-z]:[\\\\/])"
            + "[^\\r\\n<>\"|*?，。；、\u0060]+?\\.[a-z0-9]{1,12}(?=$|[\\s,;:!\\]）)】\u0060，。；、]|\\.(?:\\s|$))");
    private static final Pattern SCHEME = Pattern.compile("^[a-zA-Z][a-zA-Z0-9+.-]*:.*");
    private static final Pattern DRIVE = Pattern.compile("^/?[a-zA-Z]:[\\\\/].*");

    static boolean web(String s) {
        return s.regionMatches(true, 0, "https://", 0, 8) || s.regionMatches(true, 0, "http://", 0, 7);
    }

    static String target(String raw) {
        String s = raw.trim();
        if (s.startsWith("<") && s.endsWith(">")) s = s.substring(1, s.length()-1);
        if (web(s)) return s;
        if (s.startsWith("#")) return "";
        if (s.regionMatches(true, 0, "file:///", 0, 8)) s = s.substring(8);
        s = s.replaceFirst("#(?:L\\d+(?:C\\d+)?(?:-L?\\d+)?|page=\\d+)$", "");
        if (s.contains("%")) {
            try { s = URLDecoder.decode(s.replace("+", "%2B"), "UTF-8"); }
            catch (Exception ignored) { }
        }
        if (DRIVE.matcher(s).matches()) {
            if (s.startsWith("/")) s = s.substring(1);
        } else if (SCHEME.matcher(s).matches() || s.startsWith("/") || s.startsWith("\\") || !s.contains(".")) {
            return "";
        }
        return s.replace('/', '\\');
    }

    static int end(String text, int start) {
        int depth = 1;
        for (int i=start; i<text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\n') break;
            if (c == '(') depth++;
            else if (c == ')' && --depth == 0) return i;
        }
        return -1;
    }

    static LinkedHashSet<String> scan(String text) {
        LinkedHashSet<String> links = new LinkedHashSet<>();
        int cursor = 0;
        while (cursor < text.length()) {
            int mark = text.indexOf("](", cursor);
            int end = mark < 0 ? -1 : end(text, mark+2);
            String plain = text.substring(cursor, end < 0 ? text.length() : mark);
            Matcher paths = PATH.matcher(plain);
            while (paths.find()) links.add(target(paths.group().replaceFirst("[.,;!]+$", "")));
            if (end < 0) break;
            links.add(target(text.substring(mark+2, end)));
            cursor = end + 1;
        }
        links.remove("");
        return links;
    }

    static void collect(JSONArray out, Object source) {
        if (source instanceof JSONArray) {
            JSONArray items = (JSONArray)source;
            for (int i=0; i<items.length(); i++) collect(out, items.opt(i));
        } else if (source instanceof JSONObject) {
            JSONObject item = (JSONObject)source;
            for (String key : new String[]{"path","filePath","file_path","localPath","url","uri","files","paths","file_paths","filePaths","attachments","attachment","file","presentedFiles","uiResultMeta","images"})
                if (item.has(key)) collect(out, item.opt(key));
        } else if (source instanceof String) {
            String path = (String)source;
            if (path.startsWith("{") || path.startsWith("[")) {
                try { collect(out, new org.json.JSONTokener(path).nextValue()); return; }
                catch (Exception ignored) { }
            }
            if (!target(path).isEmpty()) out.put(path);
        }
    }

    static void attachments(JSONArray files, JSONObject message) {
        collect(files, message.opt("presentedFiles"));
        collect(files, message.opt("attachment"));
        collect(files, message.opt("uiResultMeta"));
        collect(files, message.opt("attachments"));
        collect(files, message.opt("files"));
        JSONArray blocks = message.optJSONArray("content");
        if (blocks == null) return;
        for (int i=0; i<blocks.length(); i++) {
            JSONObject block = blocks.optJSONObject(i);
            if (block == null) continue;
            String kind = block.optString("type");
            if (kind.equals("file") || kind.equals("attachment") || kind.equals("image")
                    || kind.equals("file-reference") || kind.equals("document")) collect(files, block);
            if (kind.equals("tool-result")) attachments(files, block);
        }
    }
}
