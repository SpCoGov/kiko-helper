package top.spco.kiko.ai;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/**
 * 麦泽出站 HTTP 代理选择器。
 *
 * <p>支持 {@code ai.toml} 显式指定 HTTP 代理或强制直连，留空时按优先级自动探测环境变量（{@code HTTPS_PROXY} /
 * {@code HTTP_PROXY} / {@code NO_PROXY}）、Windows 注册表系统代理以及 JVM 默认 {@link ProxySelector}，
 * 并确保本地回环地址始终直连。
 */
public final class KikoProxy {
    private static final boolean IS_WINDOWS = System.getProperty("os.name", "")
        .toLowerCase(Locale.ROOT).startsWith("windows");
    private static final long WIN_PROXY_CACHE_NANOS = TimeUnit.SECONDS.toNanos(15);

    public record WinProxySettings(boolean enabled, String proxyServer, String proxyOverride) {
        static final WinProxySettings DISABLED = new WinProxySettings(false, "", "");
    }

    private record CachedWinProxy(long expiresAtNanos, WinProxySettings settings) {}
    private static volatile CachedWinProxy cachedWinProxy;

    private static final ProxySelector DIRECT_SELECTOR = new ProxySelector() {
        @Override
        public List<Proxy> select(URI uri) {
            return List.of(Proxy.NO_PROXY);
        }

        @Override
        public void connectFailed(URI uri, SocketAddress sa, IOException ioe) {}
    };

    private static final ProxySelector AUTO_SELECTOR = new ProxySelector() {
        @Override
        public List<Proxy> select(URI uri) {
            return selectAuto(uri, System.getenv(), IS_WINDOWS ? currentWinProxy() : WinProxySettings.DISABLED);
        }

        @Override
        public void connectFailed(URI uri, SocketAddress sa, IOException ioe) {
            ProxySelector def = ProxySelector.getDefault();
            if (def != null && sa != null && ioe != null) {
                try { def.connectFailed(uri, sa, ioe); } catch (RuntimeException ignored) {}
            }
        }
    };

    private KikoProxy() {}

    /**
     * 校验并规范化 {@code ai.toml} 中的 {@code proxy} 配置值。
     */
    public static String normalizeConfigProxy(String raw) throws IOException {
        if (raw == null) return "";
        String trimmed = raw.strip();
        if (trimmed.isEmpty() || "auto".equalsIgnoreCase(trimmed) || "system".equalsIgnoreCase(trimmed)) {
            return "";
        }
        if ("direct".equalsIgnoreCase(trimmed) || "none".equalsIgnoreCase(trimmed)) {
            return "direct";
        }
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (lower.startsWith("socks://") || lower.startsWith("socks4://")
            || lower.startsWith("socks5://") || lower.startsWith("socks5h://")) {
            throw new IOException("请检查 ai.toml 中的 proxy：JDK HttpClient 仅支持 HTTP 代理隧道，请填写 http://地址:端口（例如 Clash/v2rayN 混合端口 http://127.0.0.1:7890），或填 direct 强制直连。");
        }
        String candidate = trimmed.contains("://") ? trimmed : "http://" + trimmed;
        try {
            URI uri = URI.create(candidate);
            String scheme = uri.getScheme();
            String host = uri.getHost();
            int port = uri.getPort();
            String path = uri.getRawPath();
            if (("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))
                && host != null && !host.isBlank()
                && port >= 1 && port <= 65535
                && uri.getRawUserInfo() == null
                && uri.getRawQuery() == null
                && uri.getRawFragment() == null
                && (path == null || path.isEmpty() || "/".equals(path))) {
                return "http://" + host + ":" + port;
            }
        } catch (IllegalArgumentException ignored) {
        }
        throw new IOException("请检查 ai.toml 中的 proxy：请留空（自动使用环境变量或系统代理）、填 direct（强制直连），或填写不含账号密码与查询参数的 http://地址:端口。");
    }

    public static ProxySelector selectorFor(String normalizedConfigProxy) {
        if (normalizedConfigProxy == null || normalizedConfigProxy.isEmpty()) {
            return AUTO_SELECTOR;
        }
        if ("direct".equalsIgnoreCase(normalizedConfigProxy)) {
            return DIRECT_SELECTOR;
        }
        InetSocketAddress addr = parseHttpHostPort(normalizedConfigProxy);
        return addr == null ? AUTO_SELECTOR : ProxySelector.of(addr);
    }

    /**
     * 自动为目标 URI 选择 HTTP 代理（依次检查环境变量、Windows 系统代理与 JVM 默认选择器）。
     */
    public static List<Proxy> selectAuto(URI uri, Map<String, String> env, WinProxySettings winSettings) {
        if (uri == null || uri.getHost() == null || isLoopbackHost(uri.getHost())) {
            return List.of(Proxy.NO_PROXY);
        }
        String scheme = uri.getScheme() == null ? "https" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            return List.of(Proxy.NO_PROXY);
        }
        String host = stripIpv6Brackets(uri.getHost());
        int port = uri.getPort() > 0 ? uri.getPort() : ("https".equals(scheme) ? 443 : 80);

        if (env != null) {
            String noProxy = firstNonBlank(env, "NO_PROXY", "no_proxy");
            if (matchesNoProxy(host, port, noProxy)) {
                return List.of(Proxy.NO_PROXY);
            }
            String envProxy = "https".equals(scheme)
                ? firstNonBlank(env, "HTTPS_PROXY", "https_proxy", "ALL_PROXY", "all_proxy", "HTTP_PROXY", "http_proxy")
                : firstNonBlank(env, "HTTP_PROXY", "http_proxy", "ALL_PROXY", "all_proxy");
            InetSocketAddress envAddr = parseLenientHttpProxy(envProxy);
            if (envAddr != null) {
                return List.of(new Proxy(Proxy.Type.HTTP, envAddr));
            }
        }

        InetSocketAddress winAddr = selectFromWinSettings(uri, winSettings);
        if (winAddr != null) {
            return List.of(new Proxy(Proxy.Type.HTTP, winAddr));
        }

        ProxySelector def = ProxySelector.getDefault();
        if (def != null) {
            try {
                List<Proxy> selected = def.select(uri);
                if (selected != null && !selected.isEmpty()) {
                    var httpOnly = selected.stream()
                        .filter(p -> p.type() == Proxy.Type.DIRECT || p.type() == Proxy.Type.HTTP)
                        .toList();
                    if (!httpOnly.isEmpty()) return httpOnly;
                }
            } catch (RuntimeException ignored) {
            }
        }
        return List.of(Proxy.NO_PROXY);
    }

    static InetSocketAddress selectFromWinSettings(URI uri, WinProxySettings win) {
        if (win == null || !win.enabled() || win.proxyServer().isBlank() || uri == null || uri.getHost() == null) {
            return null;
        }
        String host = stripIpv6Brackets(uri.getHost());
        if (isLoopbackHost(host) || matchesWinProxyOverride(host, win.proxyOverride())) {
            return null;
        }
        String scheme = uri.getScheme() == null ? "https" : uri.getScheme().toLowerCase(Locale.ROOT);
        String raw = win.proxyServer().strip();
        if (raw.contains("=")) {
            InetSocketAddress fallbackHttp = null;
            for (String part : raw.split(";")) {
                String entry = part.strip();
                int eq = entry.indexOf('=');
                if (eq <= 0 || eq == entry.length() - 1) continue;
                String k = entry.substring(0, eq).strip().toLowerCase(Locale.ROOT);
                String v = entry.substring(eq + 1).strip();
                if (k.equals(scheme)) {
                    InetSocketAddress exact = parseLenientHttpProxy(v);
                    if (exact != null) return exact;
                } else if ("http".equals(k) && fallbackHttp == null) {
                    fallbackHttp = parseLenientHttpProxy(v);
                }
            }
            return fallbackHttp;
        }
        return parseLenientHttpProxy(raw);
    }

    public static boolean isLoopbackHost(String rawHost) {
        if (rawHost == null || rawHost.isBlank()) return false;
        String h = stripIpv6Brackets(rawHost).toLowerCase(Locale.ROOT);
        return "localhost".equals(h)
            || h.endsWith(".localhost")
            || "127.0.0.1".equals(h)
            || h.startsWith("127.")
            || "::1".equals(h)
            || "0:0:0:0:0:0:0:1".equals(h);
    }

    static boolean matchesNoProxy(String host, int port, String noProxy) {
        if (noProxy == null || noProxy.isBlank()) return false;
        String lowerHost = host.toLowerCase(Locale.ROOT);
        for (String rawRule : noProxy.split(",")) {
            String rule = rawRule.strip().toLowerCase(Locale.ROOT);
            if (rule.isEmpty()) continue;
            if ("*".equals(rule)) return true;
            int rulePort = -1;
            int colon = rule.lastIndexOf(':');
            if (colon > 0 && rule.indexOf(':') == colon) {
                try {
                    rulePort = Integer.parseInt(rule.substring(colon + 1));
                    rule = rule.substring(0, colon);
                } catch (NumberFormatException ignored) {
                }
            }
            rule = stripIpv6Brackets(rule);
            if (rulePort > 0 && rulePort != port) continue;
            if (rule.startsWith(".")) {
                if (lowerHost.equals(rule.substring(1)) || lowerHost.endsWith(rule)) return true;
            } else if (lowerHost.equals(rule) || lowerHost.endsWith("." + rule)) {
                return true;
            }
        }
        return false;
    }

    static boolean matchesWinProxyOverride(String host, String proxyOverride) {
        if (proxyOverride == null || proxyOverride.isBlank()) return false;
        String lowerHost = host.toLowerCase(Locale.ROOT);
        for (String rawRule : proxyOverride.split(";")) {
            String rule = rawRule.strip().toLowerCase(Locale.ROOT);
            if (rule.isEmpty()) continue;
            if ("<local>".equals(rule)) {
                if (lowerHost.indexOf('.') < 0) return true;
                continue;
            }
            StringBuilder regex = new StringBuilder("^");
            for (int i = 0; i < rule.length(); i++) {
                char c = rule.charAt(i);
                if (c == '*') regex.append(".*");
                else if (c == '?') regex.append('.');
                else if ("\\.[]{}()+-^$|".indexOf(c) >= 0) regex.append('\\').append(c);
                else regex.append(c);
            }
            regex.append('$');
            if (lowerHost.matches(regex.toString())) return true;
        }
        return false;
    }

    private static InetSocketAddress parseHttpHostPort(String normalized) {
        return parseLenientHttpProxy(normalized);
    }

    static InetSocketAddress parseLenientHttpProxy(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String trimmed = raw.strip();
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (lower.startsWith("socks")) return null;
        String candidate = trimmed.contains("://") ? trimmed : "http://" + trimmed;
        try {
            URI uri = URI.create(candidate);
            String scheme = uri.getScheme();
            String host = uri.getHost();
            int port = uri.getPort();
            if (("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))
                && host != null && !host.isBlank() && port >= 1 && port <= 65535) {
                return new InetSocketAddress(stripIpv6Brackets(host), port);
            }
        } catch (IllegalArgumentException ignored) {
        }
        return null;
    }

    private static String stripIpv6Brackets(String host) {
        if (host.length() >= 2 && host.startsWith("[") && host.endsWith("]")) {
            return host.substring(1, host.length() - 1);
        }
        return host;
    }

    private static String firstNonBlank(Map<String, String> map, String... keys) {
        for (String k : keys) {
            String v = map.get(k);
            if (v != null && !v.isBlank()) return v.strip();
        }
        return null;
    }

    private static WinProxySettings currentWinProxy() {
        long now = System.nanoTime();
        CachedWinProxy cur = cachedWinProxy;
        if (cur != null && now < cur.expiresAtNanos()) {
            return cur.settings();
        }
        WinProxySettings queried = queryWindowsRegistryProxy();
        cachedWinProxy = new CachedWinProxy(now + WIN_PROXY_CACHE_NANOS, queried);
        return queried;
    }

    /**
     * 通过虚拟线程限时读取 {@code reg query} 输出以获取 Windows 当前用户代理配置，防止子进程挂起无限阻塞调用方。
     */
    private static WinProxySettings queryWindowsRegistryProxy() {
        Process process = null;
        FutureTask<byte[]> reader = null;
        try {
            process = new ProcessBuilder("reg", "query",
                "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Internet Settings")
                .redirectErrorStream(true)
                .start();
            process.getOutputStream().close();
            Process proc = process;
            long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1500);
            reader = new FutureTask<>(() -> proc.getInputStream().readNBytes(32 * 1024));
            Thread.ofVirtual().start(reader);
            byte[] out = reader.get(1500, TimeUnit.MILLISECONDS);
            long remainingNanos = Math.max(1L, deadlineNanos - System.nanoTime());
            if (!process.waitFor(remainingNanos, TimeUnit.NANOSECONDS) || process.exitValue() != 0) {
                return WinProxySettings.DISABLED;
            }
            return parseRegQueryOutput(new String(out, StandardCharsets.UTF_8));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return WinProxySettings.DISABLED;
        } catch (Exception ignored) {
            return WinProxySettings.DISABLED;
        } finally {
            if (reader != null) reader.cancel(true);
            if (process != null) process.destroyForcibly();
        }
    }

    static WinProxySettings parseRegQueryOutput(String output) {
        if (output == null || output.isBlank()) return WinProxySettings.DISABLED;
        boolean enabled = false;
        String server = "";
        String override = "";
        for (String rawLine : output.split("\\R")) {
            String line = rawLine.strip();
            if (line.isEmpty()) continue;
            String[] parts = line.split("\\s{2,}", 3);
            if (parts.length < 3) parts = line.split("\\s+", 3);
            if (parts.length < 3) continue;
            String name = parts[0].strip();
            String value = parts[2].strip();
            if ("ProxyEnable".equalsIgnoreCase(name)) {
                enabled = "0x1".equalsIgnoreCase(value) || "1".equals(value);
            } else if ("ProxyServer".equalsIgnoreCase(name)) {
                server = value;
            } else if ("ProxyOverride".equalsIgnoreCase(name)) {
                override = value;
            }
        }
        return new WinProxySettings(enabled, server, override);
    }
}
