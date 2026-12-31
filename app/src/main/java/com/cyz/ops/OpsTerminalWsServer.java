package com.cyz.ops;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import javax.websocket.EndpointConfig;
import javax.websocket.OnClose;
import javax.websocket.OnError;
import javax.websocket.OnMessage;
import javax.websocket.OnOpen;
import javax.websocket.Session;
import javax.websocket.server.ServerEndpoint;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 运维台交互式终端 WebSocket 端点（MobaXterm 体验）。
 * <p>
 * 鉴权：不依赖 /ops/** 拦截器（WS 握手路径不在其内），改为 REST 接口签发一次性令牌
 * （30 秒有效、用后即焚，见 OpsController#terminalToken），握手时校验 token 参数。
 * <p>
 * PTY：通过 resources 下的 pty-relay.py（python3）创建伪终端并跑交互式 bash，
 * 支持 vim/top 等全屏程序与实时 resize（"\x00RES:rows,cols\n" 控制消息）。
 */
@Slf4j
@Component
@ServerEndpoint(value = "/terminal-ws")
public class OpsTerminalWsServer {

    /** 并发终端会话上限 */
    private static final int MAX_SESSIONS = 2;
    /** 一次性令牌有效期（毫秒） */
    private static final long TOKEN_TTL_MS = 30_000L;
    /** 控制消息前缀（xterm 键盘输入不会出现 0x00 开头序列） */
    private static final String RESIZE_PREFIX = "\u0000RES:";

    private static final ConcurrentHashMap<String, Long> TOKENS = new ConcurrentHashMap<>();
    private static final AtomicInteger ACTIVE = new AtomicInteger(0);

    private volatile Session wsSession;
    private volatile Process process;
    private volatile Thread readerThread;

    /* ==================== 令牌（由 OpsController 调用） ==================== */

    /** 签发一次性令牌（30 秒有效） */
    public static String newToken() {
        long now = System.currentTimeMillis();
        if (TOKENS.size() > 32) {
            TOKENS.entrySet().removeIf(e -> e.getValue() < now);
        }
        String token = UUID.randomUUID().toString().replace("-", "");
        TOKENS.put(token, now + TOKEN_TTL_MS);
        return token;
    }

    /** 校验并消费一次性令牌 */
    private static boolean consumeToken(String token) {
        if (token == null || token.isEmpty()) return false;
        Long expire = TOKENS.remove(token);
        return expire != null && expire >= System.currentTimeMillis();
    }

    /* ==================== WS 生命周期 ==================== */

    @OnOpen
    public void onOpen(Session session, EndpointConfig config) {
        String token = null;
        Map<String, List<String>> params = session.getRequestParameterMap();
        if (params != null && params.containsKey("token") && !params.get("token").isEmpty()) {
            token = params.get("token").get(0);
        }
        if (!consumeToken(token)) {
            reject(session, "连接被拒绝：令牌无效或已过期");
            return;
        }
        if (ACTIVE.get() >= MAX_SESSIONS) {
            reject(session, "连接被拒绝：终端会话数已达上限（" + MAX_SESSIONS + "）");
            return;
        }
        ACTIVE.incrementAndGet();
        this.wsSession = session;
        try {
            startShell(session);
            log.info("[ops-terminal] 会话打开，当前活跃 {}", ACTIVE.get());
        } catch (Exception e) {
            log.warn("[ops-terminal] 启动 shell 失败", e);
            sendText("\u001b[31m启动 shell 失败：" + e.getMessage() + "\u001b[0m\r\n");
            cleanup();
            try { session.close(); } catch (Exception ignore) { }
        }
    }

    /** 键盘输入（文本帧）：普通按键透传 PTY；"\u0000RES:rows,cols\n" 为 resize 控制消息 */
    @OnMessage
    public void onMessage(String message, Session session) {
        if (message == null || process == null) return;
        try {
            OutputStream in = process.getOutputStream();
            synchronized (this) {
                in.write(message.getBytes(StandardCharsets.UTF_8));
                in.flush();
            }
        } catch (Exception e) {
            log.debug("[ops-terminal] 写入 stdin 失败：{}", e.getMessage());
        }
    }

    @OnClose
    public void onClose(Session session) {
        cleanup();
        log.info("[ops-terminal] 会话关闭，当前活跃 {}", ACTIVE.get());
    }

    @OnError
    public void onError(Session session, Throwable thr) {
        log.debug("[ops-terminal] 连接异常：{}", thr.getMessage());
        cleanup();
    }

    /* ==================== PTY 启动与转发 ==================== */

    private void startShell(Session session) throws Exception {
        Path relay = ensureRelayScript();
        Path shims = ensureShims();
        int rows = 30, cols = 120;
        ProcessBuilder pb = new ProcessBuilder("python3", relay.toString());
        Map<String, String> env = pb.environment();
        env.put("PTY_ROWS", String.valueOf(rows));
        env.put("PTY_COLS", String.valueOf(cols));
        env.put("PTY_SHELL", "bash");
        env.put("PTY_SHIMS", shims.toString());
        env.put("TERM", "xterm-256color");
        pb.redirectErrorStream(true);
        process = pb.start();

        sendText("\u001b[32m已连接 WSL 交互式 bash（root）。输入 exit 或点击「断开」退出。\u001b[0m\r\n");

        final Session ws = session;
        readerThread = new Thread(() -> {
            InputStream out = process.getInputStream();
            byte[] buf = new byte[8192];
            try {
                int n;
                while ((n = out.read(buf)) > 0) {
                    synchronized (OpsTerminalWsServer.this) {
                        if (wsSession == null || !wsSession.isOpen()) break;
                        wsSession.getBasicRemote().sendBinary(ByteBuffer.wrap(buf, 0, n));
                    }
                }
            } catch (Exception ignore) {
                // 连接关闭或进程退出
            }
            sendText("\r\n\u001b[33m[shell 已退出，连接关闭]\u001b[0m\r\n");
            try { ws.close(); } catch (Exception ignore) { }
        }, "ops-terminal-reader");
        readerThread.setDaemon(true);
        readerThread.start();
    }

    /** 把 resources 下的 pty-relay.py 落到应用目录（每次打开前刷新，保证与 jar 内一致） */
    private Path ensureRelayScript() throws IOException {
        Path target = Paths.get("/apps/project/wxyd/pty-relay.py");
        try (InputStream in = OpsTerminalWsServer.class.getResourceAsStream("/pty-relay.py")) {
            if (in == null) {
                throw new IOException("classpath 中找不到 pty-relay.py");
            }
            Files.createDirectories(target.getParent());
            Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
        }
        return target;
    }

    /** web 终端 PATH shim：把 rz/sz 指到页面上传/下载按钮（web 终端不透传 ZMODEM） */
    private Path ensureShims() throws IOException {
        Path dir = Paths.get("/apps/project/wxyd/shims");
        Files.createDirectories(dir);
        writeShim(dir.resolve("rz"), "echo '[web终端] rz 不可用：请点终端页顶部的「上传」按钮选择文件，"
                + "或直接把文件拖进终端（上传到 /apps/project/wxyd/uploads，再 mv/cp 到目标目录）'");
        writeShim(dir.resolve("sz"), "echo '[web终端] sz 不可用：请点终端页顶部的「下载」按钮，"
                + "输入 WSL 上的文件绝对路径即可保存到本机'");
        return dir;
    }

    private void writeShim(Path file, String body) throws IOException {
        String script = "#!/bin/bash\n" + body + "\n";
        Files.write(file, script.getBytes(StandardCharsets.UTF_8));
        Files.setPosixFilePermissions(file,
                java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"));
    }

    private synchronized void sendText(String text) {
        try {
            Session s = wsSession;
            if (s != null && s.isOpen()) {
                s.getBasicRemote().sendText(text);
            }
        } catch (Exception ignore) { }
    }

    private void cleanup() {
        try {
            Process p = process;
            if (p != null && p.isAlive()) {
                p.destroy();
            }
        } catch (Exception ignore) { }
        process = null;
        if (readerThread != null) {
            readerThread.interrupt();
            readerThread = null;
        }
        if (wsSession != null && ACTIVE.get() > 0) {
            ACTIVE.decrementAndGet();
        }
        wsSession = null;
    }

    private void reject(Session session, String reason) {
        try {
            session.getBasicRemote().sendText("\u001b[31m" + reason + "\u001b[0m\r\n");
            session.close();
        } catch (Exception ignore) { }
    }
}
