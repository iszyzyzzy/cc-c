package ccagent;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/** 动态解析手动配置、环境变量与 Windows 系统代理，避免重启游戏才生效。 */
final class Proxies extends ProxySelector {
    private static final long CACHE_NANOS = TimeUnit.SECONDS.toNanos(5);
    private final Supplier<String> configured;
    private volatile long checkedAt;
    private volatile List<Proxy> cachedWindows = List.of();
    private volatile String cachedBypass = "";

    Proxies(Supplier<String> configured) { this.configured = configured; }

    static List<Proxy> parseAddress(String raw, boolean https) {
        if (raw == null) return List.of();
        String text = raw.strip();
        if (text.isEmpty() || text.equalsIgnoreCase("auto")) return List.of();
        if (text.equalsIgnoreCase("direct") || text.equalsIgnoreCase("none") || text.equalsIgnoreCase("off"))
            return List.of(Proxy.NO_PROXY);
        // Windows ProxyServer 可能是 "http=127.0.0.1:7890;https=127.0.0.1:7890" 或单一 "127.0.0.1:10808"。
        if (text.contains("=")) {
            Map<String, String> entries = new HashMap<>();
            for (String part : text.split(";")) {
                var kv = part.split("=", 2);
                if (kv.length == 2) entries.put(kv[0].strip().toLowerCase(Locale.ROOT), kv[1].strip());
            }
            String pick = entries.get(https ? "https" : "http");
            if (pick == null) pick = entries.get(https ? "http" : "https");
            if (pick == null) return List.of();
            text = pick;
        }
        String lower = text.toLowerCase(Locale.ROOT);
        if (lower.startsWith("socks")) return List.of(); // java.net.http.HttpClient 仅原生支持 HTTP 代理隧道。
        if (!text.contains("://")) text = "http://" + text;
        try {
            URI uri = URI.create(text);
            String host = uri.getHost();
            int port = uri.getPort();
            if (host == null || host.isBlank() || port <= 0 || port > 65535) return List.of();
            return List.of(new Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved(host, port)));
        } catch (IllegalArgumentException e) { return List.of(); }
    }

    static boolean isLocal(String host) {
        if (host == null) return true;
        String h = host.toLowerCase(Locale.ROOT);
        return h.equals("localhost") || h.equals("127.0.0.1") || h.equals("::1") || h.equals("[::1]");
    }

    static boolean bypassed(String host, String override) {
        if (isLocal(host)) return true;
        if (override == null || override.isBlank()) return false;
        String h = host.toLowerCase(Locale.ROOT);
        for (String rule : override.split("[;,]")) {
            String r = rule.strip().toLowerCase(Locale.ROOT);
            if (r.isEmpty()) continue;
            if (r.equals("<local>") && !h.contains(".")) return true;
            String regex = r.replace(".", "\\.").replace("*", ".*");
            if (h.matches(regex)) return true;
        }
        return false;
    }

    @Override public List<Proxy> select(URI uri) {
        if (uri == null || isLocal(uri.getHost())) return List.of(Proxy.NO_PROXY);
        boolean https = "https".equalsIgnoreCase(uri.getScheme());
        String setting = configured == null ? "" : configured.get();
        if (setting != null && !setting.isBlank() && !setting.equalsIgnoreCase("auto")) {
            var explicit = parseAddress(setting, https);
            if (!explicit.isEmpty()) return explicit;
        }
        var jvm = fromJvmProperties(https);
        if (!jvm.isEmpty()) return jvm;
        var env = fromEnvironment(https);
        if (!env.isEmpty()) return env;
        var win = fromWindowsRegistry(uri.getHost(), https);
        if (!win.isEmpty()) return win;
        var fallback = ProxySelector.getDefault();
        if (fallback != null && fallback != this) {
            var list = fallback.select(uri);
            if (list != null && !list.isEmpty()) return list;
        }
        return List.of(Proxy.NO_PROXY);
    }

    @Override public void connectFailed(URI uri, SocketAddress sa, IOException ioe) {}

    private static List<Proxy> fromJvmProperties(boolean https) {
        String host = System.getProperty(https ? "https.proxyHost" : "http.proxyHost");
        String port = System.getProperty(https ? "https.proxyPort" : "http.proxyPort");
        if (host == null || host.isBlank()) {
            host = System.getProperty("http.proxyHost");
            port = System.getProperty("http.proxyPort");
        }
        if (host == null || host.isBlank()) return List.of();
        return parseAddress(host.strip() + ":" + (port == null || port.isBlank() ? "80" : port.strip()), https);
    }

    private static List<Proxy> fromEnvironment(boolean https) {
        String[] keys = https
            ? new String[]{"HTTPS_PROXY", "https_proxy", "HTTP_PROXY", "http_proxy", "ALL_PROXY", "all_proxy"}
            : new String[]{"HTTP_PROXY", "http_proxy", "HTTPS_PROXY", "https_proxy", "ALL_PROXY", "all_proxy"};
        for (String key : keys) {
            var parsed = parseAddress(System.getenv(key), https);
            if (!parsed.isEmpty()) return parsed;
        }
        return List.of();
    }

    private List<Proxy> fromWindowsRegistry(String host, boolean https) {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (!os.contains("win")) return List.of();
        long now = System.nanoTime();
        if (now - checkedAt > CACHE_NANOS) {
            checkedAt = now;
            refreshWindowsRegistry();
        }
        if (cachedWindows.isEmpty() || bypassed(host, cachedBypass)) return List.of();
        return cachedWindows;
    }

    private void refreshWindowsRegistry() {
        try {
            var proc = new ProcessBuilder("reg", "query",
                "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Internet Settings")
                .redirectErrorStream(true).start();
            String out;
            try (var in = proc.getInputStream()) {
                out = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
            if (!proc.waitFor(2, TimeUnit.SECONDS) || proc.exitValue() != 0) {
                cachedWindows = List.of();
                return;
            }
            boolean enabled = false;
            String server = "", override = "";
            for (String line : out.split("\\R")) {
                String t = line.strip();
                if (t.startsWith("ProxyEnable")) enabled = t.endsWith("0x1") || t.endsWith("1");
                else if (t.startsWith("ProxyServer")) server = regValue(t);
                else if (t.startsWith("ProxyOverride")) override = regValue(t);
            }
            cachedBypass = override;
            cachedWindows = enabled ? parseAddress(server, true) : List.of();
        } catch (Exception ignored) {
            cachedWindows = List.of();
        }
    }

    private static String regValue(String line) {
        var parts = line.split("\\s+", 3);
        return parts.length >= 3 ? parts[2].strip() : "";
    }
}
