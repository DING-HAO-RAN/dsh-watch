package cn.dsh.watch;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/** 局域网交接助手的 HTTP 客户端（只在后台线程调用）。 */
final class RemoteHandoff {
    private RemoteHandoff() { }

    static JSONObject requestBind(String host, int port, JSONObject body) throws Exception {
        return httpJson(host, port, "POST", "/handoff/request", body, 5000, 10000);
    }

    static JSONObject result(String host, int port, String requestId) throws Exception {
        return httpJson(host, port, "GET", "/handoff/result?id=" + Api.urlEncode(requestId), null, 5000, 10000);
    }

    static JSONObject resume(String host, int port, JSONObject body) throws Exception {
        return httpJson(host, port, "POST", "/handoff/resume", body, 5000, 30000);
    }

    private static JSONObject httpJson(String host, int port, String method, String path,
                                       JSONObject body, int connectTimeout, int readTimeout) throws Exception {
        HttpURLConnection conn = null;
        try {
            URL url = new URL("http://" + host + ":" + port + path);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod(method);
            conn.setConnectTimeout(connectTimeout);
            conn.setReadTimeout(readTimeout);
            conn.setUseCaches(false);
            conn.setRequestProperty("Accept", "application/json");
            if (body != null) {
                byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                conn.setFixedLengthStreamingMode(payload.length);
                OutputStream out = conn.getOutputStream();
                try { out.write(payload); } finally { out.close(); }
            }
            int status = conn.getResponseCode();
            InputStream stream = status >= 200 && status < 300 ? conn.getInputStream() : conn.getErrorStream();
            String text = stream == null ? "" : readAll(stream);
            JSONObject json = null;
            if (!text.trim().isEmpty()) {
                try { json = new JSONObject(text); } catch (Exception ignored) { }
            }
            if (status < 200 || status >= 300) {
                String message = json == null ? ("交接助手返回 " + status) : Api.text(json, "error");
                if (message.isEmpty()) message = "交接助手返回 " + status;
                throw new IOException(message);
            }
            if (json == null) throw new IOException("交接助手返回了无法解析的数据");
            return json;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static String readAll(InputStream stream) throws IOException {
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            int read;
            while ((read = stream.read(buffer)) >= 0) out.write(buffer, 0, read);
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } finally {
            stream.close();
        }
    }
}
