package dev.mcdevloop.core;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.BindException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * 本地控制接口（仅监听 127.0.0.1，需携带随机令牌）。
 * 端口和令牌写入会话文件，供 CLI / MCP / Agent 读取。
 */
public final class ControlServer {
    private final DevLoop loop;
    private final String token;
    private HttpServer server;
    private int port;

    public ControlServer(DevLoop loop) {
        this.loop = loop;
        byte[] b = new byte[16];
        new SecureRandom().nextBytes(b);
        this.token = HexFormat.of().formatHex(b);
    }

    public int port() { return port; }

    public void start(int preferredPort, Path sessionFile) throws IOException {
        // HttpServer 的分发线程继承“创建者线程”的守护状态：在守护线程里启动它，
        // 否则游戏崩溃后该线程会让 JVM 无法退出，变成僵尸进程。
        IOException[] err = new IOException[1];
        Thread starter = new Thread(() -> {
            try { startServer(preferredPort); } catch (IOException e) { err[0] = e; }
        }, "DevLoop-HTTP-Starter");
        starter.setDaemon(true);
        starter.start();
        try { starter.join(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        if (err[0] != null) throw err[0];
        if (server == null) throw new IOException("控制接口启动失败");

        Map<String, Object> session = new LinkedHashMap<>();
        session.put("port", port);
        session.put("token", token);
        session.put("pid", ProcessHandle.current().pid());
        session.put("startedAt", System.currentTimeMillis());
        session.put("cwd", Path.of("").toAbsolutePath().toString());
        Files.createDirectories(sessionFile.toAbsolutePath().getParent());
        Files.writeString(sessionFile, Json.write(session), StandardCharsets.UTF_8);
        sessionFile.toFile().deleteOnExit();
    }

    private void startServer(int preferredPort) throws IOException {
        // 固定绑定 IPv4 回环地址：NeoForge 等运行配置会让 Java 优先 IPv6，getLoopbackAddress() 会变成 ::1
        InetAddress lo = InetAddress.getByAddress("localhost", new byte[] {127, 0, 0, 1});
        HttpServer srv;
        try {
            srv = HttpServer.create(new InetSocketAddress(lo, preferredPort), 16);
        } catch (BindException e) {
            srv = HttpServer.create(new InetSocketAddress(lo, 0), 16);
        }
        port = srv.getAddress().getPort();
        srv.setExecutor(Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "DevLoop-HTTP");
            t.setDaemon(true);
            return t;
        }));
        srv.createContext("/", this::handle);
        srv.start();
        server = srv;
    }

    private void handle(HttpExchange ex) throws IOException {
        try {
            String auth = ex.getRequestHeaders().getFirst("X-DevLoop-Token");
            if (!token.equals(auth)) {
                send(ex, 401, Map.of("ok", false, "error", "令牌无效"));
                return;
            }
            String path = ex.getRequestURI().getPath();
            Map<String, String> q = query(ex.getRequestURI().getRawQuery());
            Map<String, Object> body = "POST".equals(ex.getRequestMethod())
                    ? Json.parseObject(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8))
                    : new HashMap<>();

            switch (path) {
                case "/status" -> send(ex, 200, loop.status());
                case "/reload" -> send(ex, 200, loop.reload(body));
                case "/command" -> send(ex, 200, loop.command(String.valueOf(body.getOrDefault("command", "")),
                        num(body.get("waitMs"), 0)));
                case "/screenshot" -> send(ex, 200, loop.adapterCall("adapter.screenshot", body));
                case "/stop" -> send(ex, 200, loop.adapterCall("adapter.stop", body));
                case "/logs" -> {
                    long since = Long.parseLong(q.getOrDefault("since", "0"));
                    int limit = Integer.parseInt(q.getOrDefault("limit", "500"));
                    String type = q.get("type");
                    String grep = q.get("grep");
                    List<Object> items = new ArrayList<>();
                    long next = since;
                    for (EventHub.Entry e : loop.hub().since(since, limit, type)) {
                        next = e.seq;
                        if (grep != null && !String.valueOf(e.data).contains(grep)) continue;
                        items.add(e.toMap());
                    }
                    Map<String, Object> r = new LinkedHashMap<>();
                    r.put("ok", true);
                    r.put("next", next);
                    r.put("items", items);
                    send(ex, 200, r);
                }
                case "/events" -> stream(ex, q);
                default -> send(ex, 404, Map.of("ok", false, "error", "未知接口: " + path));
            }
        } catch (Throwable t) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("ok", false);
            r.put("error", t.getClass().getSimpleName() + ": " + t.getMessage());
            send(ex, 500, r);
        }
    }

    /** Server-Sent Events：实时推送日志与事件，直到客户端断开。 */
    private void stream(HttpExchange ex, Map<String, String> q) throws IOException {
        boolean logs = !"0".equals(q.get("logs"));
        long since = Long.parseLong(q.getOrDefault("since", String.valueOf(loop.hub().lastSeq())));
        ex.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
        ex.getResponseHeaders().set("Cache-Control", "no-cache");
        ex.sendResponseHeaders(200, 0);
        LinkedBlockingQueue<EventHub.Entry> queue = new LinkedBlockingQueue<>(10_000);
        Consumer<EventHub.Entry> sub = e -> {
            if (logs || e.type.equals("event")) queue.offer(e);
        };
        try (OutputStream os = ex.getResponseBody()) {
            for (EventHub.Entry e : loop.hub().since(since, 10_000, logs ? null : "event")) queue.offer(e);
            loop.hub().subscribe(sub);
            while (true) {
                EventHub.Entry e = queue.poll(15, TimeUnit.SECONDS);
                String chunk = e == null ? ": ping\n\n" : "data: " + Json.write(e.toMap()) + "\n\n";
                os.write(chunk.getBytes(StandardCharsets.UTF_8));
                os.flush();
            }
        } catch (IOException | InterruptedException ignored) {
            // 客户端断开
        } finally {
            loop.hub().unsubscribe(sub);
        }
    }

    private static long num(Object o, long def) {
        return o instanceof Number n ? n.longValue() : def;
    }

    private static Map<String, String> query(String raw) {
        Map<String, String> m = new HashMap<>();
        if (raw == null) return m;
        for (String kv : raw.split("&")) {
            int i = kv.indexOf('=');
            if (i < 0) m.put(dec(kv), "");
            else m.put(dec(kv.substring(0, i)), dec(kv.substring(i + 1)));
        }
        return m;
    }

    private static String dec(String s) { return URLDecoder.decode(s, StandardCharsets.UTF_8); }

    private static void send(HttpExchange ex, int code, Map<String, Object> body) throws IOException {
        byte[] b = Json.write(body).getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.sendResponseHeaders(code, b.length);
        try (OutputStream os = ex.getResponseBody()) { os.write(b); }
    }
}
