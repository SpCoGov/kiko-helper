package top.spco.kiko.web;

import top.spco.kiko.ai.KikoModelPrices;
import top.spco.kiko.ai.OpenAi;
import top.spco.kiko.config.KikoAiConfig;
import top.spco.kiko.config.KikoConfigEditor;
import top.spco.kiko.config.KikoSettings;
import top.spco.kiko.config.KikoStorage;
import top.spco.kiko.config.KikoTelemetry;
import top.spco.kiko.session.KikoHistory;
import top.spco.kiko.session.KikoEventHistory;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * 麦泽 Web 管理面板内嵌 HTTP 服务器。
 *
 * <p>基于虚拟线程执行器承载登录鉴权、安全响应头（CSP / X-Frame-Options / CSRF 请求头校验）、静态资源白名单分发，
 * 并将仪表盘统计、对话审计和技能管理委托给对应的视图构建器。
 */
public final class KikoWebServer implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(KikoWebServer.class);
    private static final int MAX_POST_BYTES = 65536;

    public record LiveJob(String owner, String ownerName, boolean online, String kind, long chatId, long turnId,
                          String prompt, String model, String activity, String progress, int modelRound,
                          long elapsedSeconds, List<String> queued, int inboxWaiting,
                          int inputTokens, boolean inputEstimated) {
        public LiveJob(String owner, String ownerName, boolean online, String kind, long chatId, long turnId,
                       String prompt, String model, String activity, String progress, int modelRound,
                       long elapsedSeconds, List<String> queued, int inboxWaiting) {
            this(owner, ownerName, online, kind, chatId, turnId, prompt, model, activity, progress,
                modelRound, elapsedSeconds, queued, inboxWaiting, -1, false);
        }
    }

    public record LiveSnapshot(String serviceStatus, boolean serviceEnabled, int onlinePlayers, int onlineFakePlayers,
                               List<LiveJob> jobs, Set<String> onlineOwners) {}

    public interface Backend {
        String adminToken();
        default top.spco.kiko.session.AgentStore agentStore() { return null; }
        default String agentStatus() { return ""; }
        Path configFile();
        default KikoSettings serviceSettings() { return null; }
        default String saveServiceSettings(KikoSettings expected, KikoSettings next) { return "尚未加载服务配置。"; }
        default void aiConfigChanged() {}
        KikoStorage.Paths storagePaths();
        LiveSnapshot liveSnapshot();
        boolean cancelJob(String owner);
        Map<String, String> knownPlayerNames();

        default String manageSkill(String action, String name) {
            return null;
        }

        default String manageSkill(String action, String name, String description, String instructions) {
            return manageSkill(action, name);
        }

        default String manageSkill(String action, String name, String description, String instructions,
                                   List<String> allowedUsers) {
            return allowedUsers == null && !"scope".equals(action)
                ? manageSkill(action, name, description, instructions)
                : null;
        }

        default KikoTelemetry liveChatTelemetry(long chatId) {
            return null;
        }
    }

    /**
     * 读取并按文件修改时间缓存服务端 {@code usercache.json} 玩家名称映射。
     */
    public static final class UserCacheReader {
        private final KikoWebSkillView.UserCacheStore store = new KikoWebSkillView.UserCacheStore();

        public Map<String, String> read(Path file) {
            return store.read(file);
        }
    }

    private final HttpServer server;
    private final ExecutorService executor;
    private final Backend backend;
    private final KikoWebAuth auth = new KikoWebAuth();
    private final KikoStorage storage = new KikoStorage();
    private final KikoWebDashboardView dashboardView;
    private final KikoWebChatView chatView;
    private final KikoWebSkillView skillView;

    public KikoWebServer(String host, int port, Backend backend) throws IOException {
        this(host, port, backend, null);
    }

    public KikoWebServer(String host, int port, Backend backend, OpenAi.Transport quotaTransport) throws IOException {
        this.backend = backend;
        this.dashboardView = new KikoWebDashboardView(backend, quotaTransport);
        this.chatView = new KikoWebChatView(backend);
        this.skillView = new KikoWebSkillView(backend, this.chatView);
        this.server = HttpServer.create(new InetSocketAddress(host, port), 0);
        this.executor = Executors.newVirtualThreadPerTaskExecutor();
        this.server.setExecutor(this.executor);
        this.server.createContext("/", this::handle);
        this.server.start();
    }

    public InetSocketAddress address() {
        return server.getAddress();
    }

    public String issueOneTimeCode() {
        return auth.issueOneTimeCode(System.currentTimeMillis());
    }

    public void clearSessions() {
        auth.clearSessionsOnly();
    }

    @Override
    public void close() {
        close(0);
    }

    /** 切换监听地址时等待当前保存响应发送完成，避免阻塞游戏主线程。 */
    public void retire() {
        close(3);
    }

    private void close(int seconds) {
        auth.clearAll();
        server.stop(seconds);
        executor.shutdownNow();
        try {
            executor.awaitTermination(2, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            try {
                addSecurityHeaders(exchange);
                String path = exchange.getRequestURI().getPath();
                String method = exchange.getRequestMethod();
                if (path.startsWith("/api/")) {
                    exchange.getResponseHeaders().set("Cache-Control", "no-store");
                    handleApi(exchange, method, path);
                    return;
                }
                if (!"GET".equals(method) && !"HEAD".equals(method)) {
                    sendJson(exchange, 405, errorJson("不支持的请求方法。"));
                    return;
                }
                serveStatic(exchange, path, "HEAD".equals(method));
            } catch (Exception unexpected) {
                LOG.warn("处理管理面板请求失败: {} {}", exchange.getRequestMethod(), exchange.getRequestURI(), unexpected);
                try {
                    sendJson(exchange, 500, errorJson("服务器内部错误。"));
                } catch (IOException ignored) {
                }
            }
        }
    }

    private void handleApi(HttpExchange exchange, String method, String path) throws IOException {
        long now = System.currentTimeMillis();
        List<String> cookieHeaders = exchange.getRequestHeaders().get("Cookie");
        String validSessionId = auth.resolveValidSession(cookieHeaders, now);

        if ("/api/auth/session".equals(path) && "GET".equals(method)) {
            var res = new JsonObject();
            res.addProperty("authenticated", validSessionId != null);
            String adminToken = backend.adminToken();
            res.addProperty("staticTokenConfigured", adminToken != null && !adminToken.isBlank());
            res.addProperty("serverTime", now);
            sendJson(exchange, 200, res);
            return;
        }

        if ("POST".equals(method)) {
            String csrf = exchange.getRequestHeaders().getFirst(KikoWebAuth.CSRF_HEADER);
            if (!"1".equals(csrf)) {
                sendJson(exchange, 403, errorJson("缺少管理员请求头校验。"));
                return;
            }
        }

        String secureAttr = isSecureRequest(exchange) ? "; Secure" : "";

        if ("/api/auth/login".equals(path) && "POST".equals(method)) {
            JsonObject body = readJsonBody(exchange);
            if (body == null) return;
            String candidate = textField(body, "token");
            String ip = extractClientIp(exchange);
            var login = auth.login(ip, candidate, backend.adminToken(), now);
            if (!login.ok()) {
                var err = errorJson(login.error());
                if (login.retryAfterSeconds() > 0) {
                    exchange.getResponseHeaders().set("Retry-After", Long.toString(login.retryAfterSeconds()));
                    err.addProperty("retryAfterSeconds", login.retryAfterSeconds());
                }
                sendJson(exchange, login.status(), err);
                return;
            }
            exchange.getResponseHeaders().add("Set-Cookie",
                KikoWebAuth.COOKIE_NAME + "=" + login.sessionId()
                    + "; HttpOnly; SameSite=Strict; Path=/; Max-Age=" + (KikoWebAuth.SESSION_TTL_MILLIS / 1000L) + secureAttr);
            var ok = new JsonObject();
            ok.addProperty("ok", true);
            sendJson(exchange, 200, ok);
            return;
        }

        if ("/api/auth/logout".equals(path) && "POST".equals(method)) {
            if (validSessionId != null) {
                auth.logout(validSessionId);
            } else {
                for (String c : KikoWebAuth.extractCookies(cookieHeaders)) auth.logout(c);
            }
            exchange.getResponseHeaders().add("Set-Cookie",
                KikoWebAuth.COOKIE_NAME + "=; HttpOnly; SameSite=Strict; Path=/; Max-Age=0" + secureAttr);
            var ok = new JsonObject();
            ok.addProperty("ok", true);
            sendJson(exchange, 200, ok);
            return;
        }

        if (validSessionId == null) {
            sendJson(exchange, 401, errorJson("请先登录管理员面板。"));
            return;
        }

        Map<String, String> params = parseQuery(exchange.getRequestURI().getRawQuery());
        switch (path) {
            case "/api/agent" -> {
                if (!"POST".equals(method)) { sendJson(exchange,405,errorJson("请使用 POST。")); return; }
                var body=readJsonBody(exchange);
                if (body==null) return;
                var agent=backend.agentStore();
                if (agent==null) { sendJson(exchange,503,errorJson("存档任务库未就绪。")); return; }
                try {
                    var result=agent.call(top.spco.kiko.session.AgentStore.Actor.web(),textField(body,"action"),body);
                    result.addProperty("scheduler",backend.agentStatus());
                    sendJson(exchange,200,result);
                } catch(top.spco.kiko.session.AgentStore.Conflict ex) {
                    sendJson(exchange,409,errorJson(ex.getMessage()));
                } catch(IllegalArgumentException ex) {
                    sendJson(exchange,400,errorJson(ex.getMessage()));
                } catch(java.sql.SQLException ex) {
                    LOG.error("任务与记忆读写失败",ex);
                    sendJson(exchange,500,errorJson("存档读写失败。"));
                }
            }
            case "/api/config/ai", "/api/config/service" -> handleConfig(exchange, method, path.endsWith("/ai"));
            case "/api/dashboard" -> {
                if (!"GET".equals(method)) { sendJson(exchange, 405, errorJson("不支持的请求方法。")); return; }
                sendJson(exchange, 200, dashboardView.buildDashboard(params, now));
            }
            case "/api/events" -> {
                if (!"GET".equals(method)) { sendJson(exchange, 405, errorJson("不支持的请求方法。")); return; }
                var file = backend.storagePaths().chatsDb();
                long from = longParam(params, "from", 0);
                long to = longParam(params, "to", 0);
                try (var history = file != null && Files.isRegularFile(file) ? new KikoHistory(file) : null) {
                    sendJson(exchange, 200, KikoEventHistory.read(history, from, to,
                        params.getOrDefault("model", "").strip(), KikoWebDashboardView.chooseBucketMillis(from, to, now),
                        Math.clamp(longParam(params, "tzOffset", 0), -840, 840), params.getOrDefault("kind", ""),
                        Math.clamp(longParam(params, "limit", 15), 1, 50),
                        Math.clamp(longParam(params, "offset", 0), 0, Integer.MAX_VALUE)));
                } catch (java.sql.SQLException error) {
                    throw new IOException("读取事件记录失败", error);
                }
            }
            case "/api/chats" -> {
                if (!"GET".equals(method)) { sendJson(exchange, 405, errorJson("不支持的请求方法。")); return; }
                sendJson(exchange, 200, chatView.buildChatsList(params));
            }
            case "/api/chats/detail" -> {
                if (!"GET".equals(method)) { sendJson(exchange, 405, errorJson("不支持的请求方法。")); return; }
                long id = longParam(params, "id", 0L);
                if (id <= 0) { sendJson(exchange, 400, errorJson("请指定有效的对话编号。")); return; }
                JsonObject detail = chatView.buildChatDetail(id, params, now);
                if (detail == null) { sendJson(exchange, 404, errorJson("找不到这段对话。")); return; }
                sendJson(exchange, 200, detail);
            }
            case "/api/tools/io" -> {
                if (!"GET".equals(method)) { sendJson(exchange, 405, errorJson("不支持的请求方法。")); return; }
                JsonObject io = chatView.buildToolCallIo(params);
                if (io == null) { sendJson(exchange, 404, errorJson("找不到该工具调用记录。")); return; }
                sendJson(exchange, 200, io);
            }
            case "/api/tools/calls" -> {
                if (!"GET".equals(method)) { sendJson(exchange, 405, errorJson("不支持的请求方法。")); return; }
                sendJson(exchange, 200, dashboardView.buildToolCalls(params));
            }
            case "/api/skills" -> {
                if (!"GET".equals(method)) { sendJson(exchange, 405, errorJson("不支持的请求方法。")); return; }
                sendJson(exchange, 200, skillView.buildSkills(params));
            }
            case "/api/skills/manage" -> {
                if (!"POST".equals(method)) { sendJson(exchange, 405, errorJson("不支持的请求方法。")); return; }
                JsonObject body = readJsonBody(exchange);
                if (body == null) return;
                String action = textField(body, "action");
                String name = textField(body, "name");
                String description = rawStringField(body, "description");
                String instructions = rawStringField(body, "instructions");
                List<String> allowedUsers;
                try {
                    allowedUsers = KikoWebSkillView.parseAllowedUsersField(body);
                } catch (IllegalArgumentException invalidUsers) {
                    sendJson(exchange, 400, errorJson(invalidUsers.getMessage()));
                    return;
                }
                String problem = skillView.applySkillManage(action, name, description, instructions, allowedUsers);
                if (!problem.isEmpty()) {
                    sendJson(exchange, 400, errorJson(problem));
                    return;
                }
                var res = new JsonObject();
                res.addProperty("ok", true);
                res.addProperty("action", action);
                res.addProperty("name", name);
                sendJson(exchange, 200, res);
            }
            case "/api/quota" -> {
                if (!"GET".equals(method)) { sendJson(exchange, 405, errorJson("不支持的请求方法。")); return; }
                sendJson(exchange, 200, dashboardView.buildQuota(params, now));
            }
            case "/api/storage" -> {
                if (!"GET".equals(method)) { sendJson(exchange, 405, errorJson("不支持的请求方法。")); return; }
                boolean refresh = "true".equalsIgnoreCase(params.getOrDefault("refresh", "false"));
                sendJson(exchange, 200, storage.inspect(backend.storagePaths(), refresh, now));
            }
            case "/api/jobs/cancel" -> {
                if (!"POST".equals(method)) { sendJson(exchange, 405, errorJson("不支持的请求方法。")); return; }
                JsonObject body = readJsonBody(exchange);
                if (body == null) return;
                String owner = textField(body, "owner");
                if (owner.isEmpty()) { sendJson(exchange, 400, errorJson("请指定要取消任务的玩家标识。")); return; }
                boolean cancelled = backend.cancelJob(owner);
                var res = new JsonObject();
                res.addProperty("cancelled", cancelled);
                res.addProperty("owner", owner);
                sendJson(exchange, 200, res);
            }
            default -> sendJson(exchange, 404, errorJson("未知的 API 路径。"));
        }
    }

    private void handleConfig(HttpExchange exchange, String method, boolean ai) throws IOException {
        if (!"GET".equals(method) && !"POST".equals(method)) {
            sendJson(exchange, 405, errorJson("不支持的请求方法。"));
            return;
        }
        boolean write = "POST".equals(method);
        var body = write ? readJsonBody(exchange) : null;
        if (write && body == null) return;
        JsonObject result;
        try {
            if (ai) {
                Path file = backend.configFile();
                if (file == null) throw new IOException("模型配置尚未就绪。");
                result = write ? KikoConfigEditor.saveAi(file, body) : KikoConfigEditor.readAi(file);
                if (write) backend.aiConfigChanged();
            } else {
                var before = backend.serviceSettings();
                if (before == null) throw new IOException("服务配置尚未就绪。");
                var next = write ? KikoConfigEditor.editService(before, body) : before;
                result = KikoConfigEditor.service(next);
                if (!next.equals(before)) {
                    var old = before.web();
                    var web = next.web();
                    boolean rebind = web.enabled() && (!old.enabled() || old.port() != web.port() || !old.host().equals(web.host()));
                    if (rebind) checkListener(web, old);
                    String error = backend.saveServiceSettings(before, next);
                    if (error != null) throw new IOException(error);
                    boolean reauth = rebind || !web.enabled() || !web.adminToken().equals(old.adminToken());
                    if (reauth) auth.clearAll();
                    result.addProperty("reauthenticate", reauth);
                    result.addProperty("listenerChanged", rebind);
                }
            }
        } catch (KikoConfigEditor.Conflict changed) {
            sendJson(exchange, 409, errorJson(changed.getMessage()));
            return;
        } catch (IOException invalid) {
            sendJson(exchange, 400, errorJson(invalid.getMessage()));
            return;
        } catch (RuntimeException invalid) {
            // TOML、JSON 或数值转换异常可能回显输入内容，不能把凭据写入日志或响应。
            sendJson(exchange, 400, errorJson("配置格式或字段类型无效，请检查输入。"));
            return;
        }
        sendJson(exchange, 200, result);
    }

    private static void checkListener(KikoSettings.Web next, KikoSettings.Web old) throws IOException {
        // 同端口切换网卡时旧监听仍在使用该端口，先校验目标网卡是否可绑定。
        try (var probe = new java.net.ServerSocket()) {
            int port = old.enabled() && old.port() == next.port() ? 0 : next.port();
            probe.bind(new InetSocketAddress(next.host(), port));
        } catch (IOException | IllegalArgumentException failure) {
            throw new IOException("无法监听此地址或端口，请检查网卡地址和端口占用。");
        }
    }

    private void serveStatic(HttpExchange exchange, String path, boolean headOnly) throws IOException {
        String resource;
        String contentType;
        switch (path) {
            case "/", "/index.html" -> {
                resource = "/web/index.html";
                contentType = "text/html; charset=utf-8";
            }
            case "/base.css", "/app.css", "/config.css", "/events.css", "/agent.css" -> {
                resource = "/web" + path;
                contentType = "text/css; charset=utf-8";
            }
            case "/core.js", "/tools.js", "/chats.js", "/panels.js", "/config.js", "/events.js", "/flow.js", "/agent.js", "/app.js" -> {
                resource = "/web" + path;
                contentType = "application/javascript; charset=utf-8";
            }
            case "/kiko-avatar.png" -> {
                resource = "/web/kiko-avatar.png";
                contentType = "image/png";
            }
            case "/favicon.ico" -> {
                exchange.sendResponseHeaders(204, -1);
                return;
            }
            default -> {
                sendJson(exchange, 404, errorJson("页面不存在。"));
                return;
            }
        }
        byte[] bytes;
        try (InputStream stream = KikoWebServer.class.getResourceAsStream(resource)) {
            if (stream == null) {
                sendJson(exchange, 404, errorJson("静态资源缺失。"));
                return;
            }
            bytes = stream.readAllBytes();
        }
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.getResponseHeaders().set("Cache-Control", "no-cache");
        if (headOnly) {
            exchange.sendResponseHeaders(200, -1);
        } else {
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }

    static KikoAiConfig loadAiConfig(Backend backend) {
        Path file = backend.configFile();
        if (file == null || !Files.isRegularFile(file)) return null;
        try {
            return KikoAiConfig.load(file);
        } catch (IOException invalid) {
            return null;
        }
    }

    static String displayName(String owner, String storedName, Map<String, String> knownNames) {
        if (KikoEventHistory.OWNER.equals(owner)) return "世界事件";
        if ("console".equalsIgnoreCase(owner)) return "Console";
        if (storedName != null && !storedName.isBlank()) return storedName;
        if (owner != null && knownNames != null) {
            String cached = knownNames.get(owner.toLowerCase(Locale.ROOT));
            if (cached != null && !cached.isBlank()) return cached;
        }
        return owner == null ? "" : owner;
    }

    static JsonObject modelCallToJson(KikoHistory.ModelCallRecord c, Map<String, String> names) {
        var json = new JsonObject();
        json.addProperty("id", c.id());
        json.addProperty("createdAt", c.createdAt());
        json.addProperty("owner", c.owner());
        json.addProperty("ownerName", displayName(c.owner(), c.ownerName(), names));
        json.addProperty("chatId", c.chatId());
        json.addProperty("turnId", c.turnId());
        json.addProperty("source", c.source());
        json.addProperty("provider", c.provider());
        json.addProperty("model", c.model());
        json.addProperty("inputTokens", c.inputTokens());
        json.addProperty("cachedInputTokens", c.cachedInputTokens());
        json.addProperty("cacheWriteTokens", c.cacheWriteTokens());
        json.addProperty("outputTokens", c.outputTokens());
        json.addProperty("reasoningTokens", c.reasoningTokens());
        json.addProperty("webSearches", c.webSearches());
        json.addProperty("priced", c.costNanos() != null);
        json.addProperty("costUsd", c.costNanos() == null ? "0.000000" : KikoModelPrices.formatUsd(c.costNanos()));
        json.addProperty("durationMs", c.durationMs());
        json.addProperty("status", c.status());
        return json;
    }

    static JsonObject toolCallToJson(KikoHistory.ToolCallRecord c, Map<String, String> names) {
        var json = new JsonObject();
        json.addProperty("id", c.id());
        json.addProperty("createdAt", c.createdAt());
        json.addProperty("owner", c.owner());
        json.addProperty("ownerName", displayName(c.owner(), c.ownerName(), names));
        json.addProperty("chatId", c.chatId());
        json.addProperty("turnId", c.turnId());
        json.addProperty("source", c.source());
        json.addProperty("model", c.model());
        json.addProperty("tool", c.tool());
        json.addProperty("status", c.status());
        json.addProperty("durationMs", c.durationMs());
        String args = c.arguments() == null ? "" : c.arguments();
        String out = c.output() == null ? "" : c.output();
        json.addProperty("arguments", args);
        json.addProperty("output", out);
        json.addProperty("argLength", args.length());
        json.addProperty("outputLength", out.length());
        json.addProperty("ioDeferred", false);
        return json;
    }

    static JsonObject toolCallStubToJson(KikoHistory.ToolCallStub c, Map<String, String> names) {
        var json = new JsonObject();
        json.addProperty("id", c.id());
        json.addProperty("createdAt", c.createdAt());
        json.addProperty("owner", c.owner());
        json.addProperty("ownerName", displayName(c.owner(), c.ownerName(), names));
        json.addProperty("chatId", c.chatId());
        json.addProperty("turnId", c.turnId());
        json.addProperty("source", c.source());
        json.addProperty("model", c.model());
        json.addProperty("tool", c.tool());
        json.addProperty("status", c.status());
        json.addProperty("durationMs", c.durationMs());
        json.addProperty("arguments", c.arguments() == null ? "" : c.arguments());
        json.addProperty("output", "");
        json.addProperty("argLength", c.argLength());
        json.addProperty("outputLength", c.outputLength());
        json.addProperty("ioDeferred", c.ioDeferred());
        return json;
    }

    private static boolean isLoopbackPeer(HttpExchange exchange) {
        return exchange.getRemoteAddress() != null
            && exchange.getRemoteAddress().getAddress() != null
            && exchange.getRemoteAddress().getAddress().isLoopbackAddress();
    }

    private static String extractClientIp(HttpExchange exchange) {
        if (isLoopbackPeer(exchange)) {
            String xff = exchange.getRequestHeaders().getFirst("X-Forwarded-For");
            if (xff != null && !xff.isBlank()) {
                int comma = xff.indexOf(',');
                String first = (comma >= 0 ? xff.substring(0, comma) : xff).strip();
                if (!first.isEmpty()) return first;
            }
        }
        return exchange.getRemoteAddress() != null && exchange.getRemoteAddress().getAddress() != null
            ? exchange.getRemoteAddress().getAddress().getHostAddress() : "unknown";
    }

    private static boolean isSecureRequest(HttpExchange exchange) {
        if (!isLoopbackPeer(exchange)) return false;
        String forwarded = exchange.getRequestHeaders().getFirst("X-Forwarded-Proto");
        if (forwarded == null || forwarded.isBlank()) return false;
        int comma = forwarded.indexOf(',');
        String first = (comma >= 0 ? forwarded.substring(0, comma) : forwarded).strip();
        return "https".equalsIgnoreCase(first);
    }

    private static void addSecurityHeaders(HttpExchange exchange) {
        var headers = exchange.getResponseHeaders();
        headers.set("X-Content-Type-Options", "nosniff");
        headers.set("X-Frame-Options", "DENY");
        headers.set("Referrer-Policy", "no-referrer");
        headers.set("Content-Security-Policy",
            "default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; connect-src 'self'; frame-ancestors 'none'");
    }

    private JsonObject readJsonBody(HttpExchange exchange) throws IOException {
        byte[] bytes = exchange.getRequestBody().readNBytes(MAX_POST_BYTES + 1);
        if (bytes.length > MAX_POST_BYTES) {
            sendJson(exchange, 413, errorJson("请求体过大。"));
            return null;
        }
        try {
            String raw = new String(bytes, StandardCharsets.UTF_8);
            JsonElement parsed = raw.isBlank() ? new JsonObject() : JsonParser.parseString(raw);
            if (!(parsed instanceof JsonObject obj)) {
                sendJson(exchange, 400, errorJson("请求体必须是 JSON 对象。"));
                return null;
            }
            return obj;
        } catch (JsonParseException invalid) {
            sendJson(exchange, 400, errorJson("无效的 JSON 请求体。"));
            return null;
        }
    }

    private static void sendJson(HttpExchange exchange, int status, JsonObject body) throws IOException {
        byte[] bytes = OpenAi.JSON.toJson(body).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        if ("HEAD".equalsIgnoreCase(exchange.getRequestMethod())) {
            exchange.sendResponseHeaders(status, -1);
            return;
        }
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private static JsonObject errorJson(String message) {
        var err = new JsonObject();
        err.addProperty("error", message);
        return err;
    }

    static String textField(JsonObject obj, String name) {
        JsonElement el = obj.get(name);
        return el != null && el.isJsonPrimitive() && el.getAsJsonPrimitive().isString() ? el.getAsString().strip() : "";
    }

    static String rawStringField(JsonObject obj, String name) {
        JsonElement el = obj.get(name);
        return el != null && el.isJsonPrimitive() && el.getAsJsonPrimitive().isString() ? el.getAsString() : "";
    }

    private static Map<String, String> parseQuery(String rawQuery) {
        if (rawQuery == null || rawQuery.isBlank()) return Map.of();
        var map = new LinkedHashMap<String, String>();
        for (String pair : rawQuery.split("&")) {
            if (pair.isEmpty()) continue;
            int eq = pair.indexOf('=');
            if (eq < 0) {
                map.put(safeUrlDecode(pair), "");
            } else {
                String key = safeUrlDecode(pair.substring(0, eq));
                String val = safeUrlDecode(pair.substring(eq + 1));
                map.put(key, val);
            }
        }
        return map;
    }

    private static String safeUrlDecode(String raw) {
        try {
            return URLDecoder.decode(raw, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException malformed) {
            return raw;
        }
    }

    static long longParam(Map<String, String> params, String key, long fallback) {
        String raw = params.get(key);
        if (raw == null || raw.isBlank()) return fallback;
        try {
            return Long.parseLong(raw.strip());
        } catch (NumberFormatException invalid) {
            return fallback;
        }
    }
}
