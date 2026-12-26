package cn.dsh.watch;

import android.os.Handler;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 局域网发现：寻找运行着「DSH Remote 账号交接助手」的电脑。
 *
 * 助手不转发业务数据，只把本机 ds-harness-remote 插件账号登记成手表专用客户端，
 * 之后的会话、文件、终端都走 remote 插件自己的加密通道。
 */
final class Discovery {
    private static final int DISCOVERY_PORT = 19391;
    private static final String SERVICE_TAG = "dsh-watch-remote-handoff/1";
    private static final String QUERY_TAG = "dsh-watch-query";
    private static final int LISTEN_TIMEOUT_MS = 4_000;

    static final class Account {
        final String account;
        final String serverUrl;
        final String hostDeviceId;
        final String hostName;
        final String hostPublicKey;

        Account(String account, String serverUrl, String hostDeviceId, String hostName, String hostPublicKey) {
            this.account = account == null ? "" : account;
            this.serverUrl = serverUrl == null ? "" : serverUrl;
            this.hostDeviceId = hostDeviceId == null ? "" : hostDeviceId;
            this.hostName = hostName == null ? "" : hostName;
            this.hostPublicKey = hostPublicKey == null ? "" : hostPublicKey;
        }
    }

    static final class Found {
        final String host;
        final int port;
        final String name;
        final List<Account> accounts;

        Found(String host, int port, String name, List<Account> accounts) {
            this.host = host;
            this.port = port;
            this.name = name == null ? "" : name;
            this.accounts = accounts;
        }
    }

    interface Callback {
        /** 收到至少一个交接助手时回调；超时未发现则传入空列表。 */
        void onFound(List<Found> services);
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private DatagramSocket socket;

    void listen(final Callback callback) {
        new Thread(new Runnable() {
            @Override public void run() {
                final Map<String, Found> found = new LinkedHashMap<String, Found>();
                DatagramSocket local = null;
                try {
                    local = new DatagramSocket(null);
                    local.setReuseAddress(true);
                    local.bind(new InetSocketAddress(DISCOVERY_PORT));
                    socket = local;
                    sendQuery(local);
                    local.setSoTimeout(600);
                    long deadline = System.currentTimeMillis() + LISTEN_TIMEOUT_MS;
                    byte[] buffer = new byte[8192];
                    int roundsWithoutNew = 0;
                    while (System.currentTimeMillis() < deadline) {
                        DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
                        try {
                            local.receive(packet);
                        } catch (SocketTimeoutException timeout) {
                            roundsWithoutNew++;
                            if (found.isEmpty() && roundsWithoutNew <= 4) sendQuery(local);
                            if (roundsWithoutNew > 6) break;
                            continue;
                        }
                        String text = new String(packet.getData(), 0, packet.getLength(), StandardCharsets.UTF_8).trim();
                        Found service = parse(text, packet.getAddress());
                        if (service == null) continue;
                        roundsWithoutNew = 0;
                        String key = service.host + ":" + service.port;
                        if (!found.containsKey(key)) found.put(key, service);
                    }
                } catch (Exception ignored) {
                    // 收不到时由界面提供重试与手动登录。
                } finally {
                    if (local != null) local.close();
                    socket = null;
                }
                final List<Found> result = new ArrayList<Found>(found.values());
                main.post(new Runnable() {
                    @Override public void run() { callback.onFound(result); }
                });
            }
        }, "dsh-remote-discovery").start();
    }

    private static void sendQuery(DatagramSocket local) {
        try {
            local.setBroadcast(true);
            JSONObject query = new JSONObject();
            query.put("service", QUERY_TAG);
            query.put("want", "remote-account");
            byte[] bytes = query.toString().getBytes(StandardCharsets.UTF_8);
            local.send(new DatagramPacket(bytes, bytes.length,
                    InetAddress.getByName("255.255.255.255"), DISCOVERY_PORT));
            try {
                String subnet = subnetBroadcast();
                if (subnet != null) {
                    local.send(new DatagramPacket(bytes, bytes.length,
                            InetAddress.getByName(subnet), DISCOVERY_PORT));
                }
            } catch (Exception ignored) { }
        } catch (Exception ignored) { }
    }

    private static String subnetBroadcast() {
        try {
            java.util.Enumeration<java.net.NetworkInterface> nics =
                    java.net.NetworkInterface.getNetworkInterfaces();
            while (nics != null && nics.hasMoreElements()) {
                java.net.NetworkInterface nic = nics.nextElement();
                if (!nic.isUp() || nic.isLoopback()) continue;
                for (java.net.InterfaceAddress address : nic.getInterfaceAddresses()) {
                    InetAddress broadcast = address.getBroadcast();
                    if (broadcast != null) return broadcast.getHostAddress();
                }
            }
        } catch (Exception ignored) { }
        return null;
    }

    private static Found parse(String text, InetAddress from) {
        try {
            JSONObject json = new JSONObject(text);
            if (!SERVICE_TAG.equals(json.optString("service", ""))) return null;
            int port = json.optInt("port", 0);
            if (port <= 0 || port > 65535) return null;
            List<Account> accounts = new ArrayList<Account>();
            JSONArray array = json.optJSONArray("accounts");
            if (array != null) {
                for (int i = 0; i < array.length(); i++) {
                    JSONObject item = array.optJSONObject(i);
                    if (item == null) continue;
                    Account account = new Account(
                            item.optString("account", ""),
                            item.optString("serverUrl", ""),
                            item.optString("hostDeviceId", ""),
                            item.optString("hostName", ""),
                            item.optString("hostPublicKey", ""));
                    if (!account.hostDeviceId.isEmpty() && !account.serverUrl.isEmpty()) accounts.add(account);
                }
            }
            return new Found(from.getHostAddress(), port, json.optString("name", ""), accounts);
        } catch (Exception error) {
            return null;
        }
    }

    void cancel() {
        DatagramSocket local = socket;
        if (local != null) local.close();
    }
}
