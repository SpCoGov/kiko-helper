package top.spco.kiko.web;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Web 管理后台的认证、会话 Cookie、CSRF 请求头常量及登录防暴力破解管理器。
 *
 * <p>支持两种登录凭据：游戏内或控制台通过 {@code /kiko web} 签发的一次性 192-bit 随机登录码（5 分钟有效），
 * 以及 {@code service.toml} 中配置的固定管理员密钥；对固定密钥尝试按客户端 IP（IPv6 归一化至 /64 前缀）实施滑动窗口限流。
 */
public final class KikoWebAuth {
    public static final String COOKIE_NAME = "kiko_admin_session";
    public static final String CSRF_HEADER = "X-Kiko-Admin";
    public static final long CODE_TTL_MILLIS = 5 * 60_000L;
    public static final long SESSION_TTL_MILLIS = 12 * 3600_000L;
    public static final long MAX_SESSION_LIFETIME_MILLIS = 7L * 24 * 3600_000L;
    public static final long RATE_WINDOW_MILLIS = 5 * 60_000L;
    public static final int MAX_FAILED_ATTEMPTS = 5;

    private static final int MAX_CODES = 16;
    private static final int MAX_SESSIONS = 32;
    private static final int MAX_TRACKED_IPS = 512;

    public record LoginResult(boolean ok, String sessionId, int status, String error, long retryAfterSeconds) {}

    private record SessionEntry(long createdAt, long expiresAt) {
        boolean isValid(long nowMillis) {
            return expiresAt > nowMillis && nowMillis - createdAt < MAX_SESSION_LIFETIME_MILLIS;
        }
    }

    private static final class AttemptWindow {
        public int count;
        public long windowStart;
    }

    private final SecureRandom random = new SecureRandom();
    private final Map<String, Long> oneTimeCodes = new LinkedHashMap<>();
    private final Map<String, SessionEntry> sessions = new LinkedHashMap<>(16, 0.75f, true);
    private final Map<String, AttemptWindow> failures = new LinkedHashMap<>();

    /**
     * 签发一个 5 分钟有效的一次性管理员登录码；超出容量上限时淘汰最早签发的登录码。
     */
    public synchronized String issueOneTimeCode(long nowMillis) {
        prune(nowMillis);
        while (oneTimeCodes.size() >= MAX_CODES) {
            Iterator<String> it = oneTimeCodes.keySet().iterator();
            if (!it.hasNext()) break;
            it.next();
            it.remove();
        }
        byte[] bytes = new byte[24];
        random.nextBytes(bytes);
        String code = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        oneTimeCodes.put(code, nowMillis + CODE_TTL_MILLIS);
        return code;
    }

    /**
     * 校验登录凭据并签发后台会话 ID。
     */
    public synchronized LoginResult login(String clientIp, String candidate, String configuredAdminToken, long nowMillis) {
        prune(nowMillis);
        String ip = normalizeClientKey(clientIp);
        String secret = candidate == null ? "" : candidate.strip();
        if (secret.isEmpty()) {
            return new LoginResult(false, null, 400, "请输入管理员访问密钥或一次性登录码。", 0);
        }

        // 优先校验控制台签发的 192-bit 一次性登录码，避免反向代理共享出口 IP 导致 /kiko web 无法应急登录
        String consumedKey = null;
        for (var entry : oneTimeCodes.entrySet()) {
            if (entry.getValue() > nowMillis && constantTimeEquals(secret, entry.getKey())) {
                consumedKey = entry.getKey();
            }
        }
        if (consumedKey != null) {
            oneTimeCodes.remove(consumedKey);
            return issueSession(ip, nowMillis);
        }

        AttemptWindow window = failures.get(ip);
        if (window != null && window.count >= MAX_FAILED_ATTEMPTS) {
            long remainingMs = (window.windowStart + RATE_WINDOW_MILLIS) - nowMillis;
            if (remainingMs > 0) {
                long retrySeconds = Math.max(1L, (remainingMs + 999L) / 1000L);
                return new LoginResult(false, null, 429,
                    "登录尝试过于频繁，请在 " + retrySeconds + " 秒后重试。", retrySeconds);
            }
            failures.remove(ip);
        }

        String staticToken = configuredAdminToken == null ? "" : configuredAdminToken.strip();
        boolean matched = !staticToken.isEmpty() && constantTimeEquals(secret, staticToken);
        if (!matched) {
            recordFailure(ip, nowMillis);
            return new LoginResult(false, null, 401, "密钥无效或一次性登录码已过期。", 0);
        }

        return issueSession(ip, nowMillis);
    }

    private LoginResult issueSession(String ip, long nowMillis) {
        failures.remove(ip);
        while (sessions.size() >= MAX_SESSIONS) {
            Iterator<String> it = sessions.keySet().iterator();
            if (!it.hasNext()) break;
            it.next();
            it.remove();
        }
        byte[] sessionBytes = new byte[32];
        random.nextBytes(sessionBytes);
        String sessionId = Base64.getUrlEncoder().withoutPadding().encodeToString(sessionBytes);
        sessions.put(sessionId, new SessionEntry(nowMillis, nowMillis + SESSION_TTL_MILLIS));
        return new LoginResult(true, sessionId, 200, "", 0);
    }

    /**
     * 校验指定会话 ID 是否仍在有效期内，并在不超过最长总生命周期的前提下自动续期滑动过期时间。
     */
    public synchronized boolean validSession(String sessionId, long nowMillis) {
        if (sessionId == null || sessionId.isBlank()) return false;
        prune(nowMillis);
        SessionEntry entry = sessions.get(sessionId);
        if (entry == null || !entry.isValid(nowMillis)) {
            sessions.remove(sessionId);
            return false;
        }
        sessions.put(sessionId, new SessionEntry(entry.createdAt(),
            Math.min(nowMillis + SESSION_TTL_MILLIS, entry.createdAt() + MAX_SESSION_LIFETIME_MILLIS)));
        return true;
    }

    public synchronized void logout(String sessionId) {
        if (sessionId != null) sessions.remove(sessionId);
    }

    public synchronized void clearSessionsOnly() {
        sessions.clear();
    }

    public synchronized void clearAll() {
        oneTimeCodes.clear();
        sessions.clear();
        failures.clear();
    }

    private void recordFailure(String ip, long nowMillis) {
        AttemptWindow window = failures.get(ip);
        if (window == null || nowMillis - window.windowStart >= RATE_WINDOW_MILLIS) {
            while (failures.size() >= MAX_TRACKED_IPS) {
                Iterator<String> it = failures.keySet().iterator();
                if (!it.hasNext()) break;
                it.next();
                it.remove();
            }
            window = new AttemptWindow();
            window.windowStart = nowMillis;
            window.count = 1;
            failures.put(ip, window);
        } else {
            window.count++;
        }
    }

    private void prune(long nowMillis) {
        oneTimeCodes.entrySet().removeIf(e -> e.getValue() <= nowMillis);
        sessions.entrySet().removeIf(e -> !e.getValue().isValid(nowMillis));
        failures.entrySet().removeIf(e -> nowMillis - e.getValue().windowStart >= RATE_WINDOW_MILLIS);
    }

    /**
     * 从 HTTP 请求的多个 {@code Cookie} 头中查找首个有效的后台会话 ID 并自动滑动续期。
     */
    public synchronized String resolveValidSession(List<String> cookieHeaders, long nowMillis) {
        if (cookieHeaders == null || cookieHeaders.isEmpty()) return null;
        prune(nowMillis);
        for (String candidate : extractCookies(cookieHeaders)) {
            SessionEntry entry = sessions.get(candidate);
            if (entry != null && entry.isValid(nowMillis)) {
                sessions.put(candidate, new SessionEntry(entry.createdAt(),
                    Math.min(nowMillis + SESSION_TTL_MILLIS, entry.createdAt() + MAX_SESSION_LIFETIME_MILLIS)));
                return candidate;
            }
            if (entry != null) {
                sessions.remove(candidate);
            }
        }
        return null;
    }

    /**
     * 规范化客户端 IP 作为限流键；非回环 IPv6 地址掩码到 /64 前缀以防止单网段轮换地址绕过限流。
     */
    public static String normalizeClientKey(String clientIp) {
        if (clientIp == null || clientIp.isBlank()) return "unknown";
        String trimmed = clientIp.strip();
        int zoneIdx = trimmed.indexOf('%');
        if (zoneIdx > 0) trimmed = trimmed.substring(0, zoneIdx);
        if (trimmed.indexOf(':') >= 0) {
            try {
                InetAddress addr = InetAddress.getByName(trimmed);
                if (addr instanceof Inet6Address v6) {
                    byte[] raw = v6.getAddress();
                    if (!v6.isLoopbackAddress() && raw.length == 16) {
                        Arrays.fill(raw, 8, 16, (byte) 0);
                        return InetAddress.getByAddress(raw).getHostAddress() + "/64";
                    }
                }
            } catch (UnknownHostException ignored) {
            }
        }
        return trimmed;
    }

    /**
     * 常量时间字符串比对，避免通过响应耗时侧信道猜测静态密钥。
     */
    public static boolean constantTimeEquals(String a, String b) {
        byte[] left = a.getBytes(StandardCharsets.UTF_8);
        byte[] right = b.getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(left, right);
    }

    public static String extractCookie(String cookieHeader) {
        if (cookieHeader == null || cookieHeader.isBlank()) return null;
        List<String> list = extractCookies(List.of(cookieHeader));
        return list.isEmpty() ? null : list.getFirst();
    }

    public static List<String> extractCookies(List<String> cookieHeaders) {
        if (cookieHeaders == null || cookieHeaders.isEmpty()) return List.of();
        var values = new ArrayList<String>(2);
        for (String cookieHeader : cookieHeaders) {
            if (cookieHeader == null || cookieHeader.isBlank()) continue;
            for (String part : cookieHeader.split(";")) {
                String trimmed = part.strip();
                int eq = trimmed.indexOf('=');
                if (eq > 0 && COOKIE_NAME.equals(trimmed.substring(0, eq).strip())) {
                    String val = trimmed.substring(eq + 1).strip();
                    if (!val.isEmpty()) values.add(val);
                }
            }
        }
        return values;
    }
}
