package ccagent;

import com.google.gson.*;
import java.io.*;
import java.net.ProxySelector;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.function.Supplier;
import static java.nio.charset.StandardCharsets.UTF_8;

final class OpenAI {
    static final Gson JSON = new Gson();
    static final String RESOURCE = "https://api.openai.com/v1";
    static final String ISSUER = "https://auth.openai.com";
    final HttpClient http;
    final URI api, auth;

    OpenAI(HttpClient http, URI api, URI auth) {
        this.http = http;
        this.api = api;
        this.auth = auth;
    }

    static OpenAI production() {
        return production(() -> "auto");
    }

    static OpenAI production(Supplier<String> proxySetting) {
        // 默认 HTTP/1.1 并启用动态代理选择，兼容 Windows 系统代理与 TUN 虚拟网卡。
        return new OpenAI(HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .proxy(new Proxies(proxySetting))
            .connectTimeout(Duration.ofSeconds(20)).build(),
            URI.create(RESOURCE + "/"), URI.create(ISSUER));
    }

    static String describe(Throwable error) {
        if (error == null) return "未知错误";
        Throwable root = error;
        while (root.getCause() != null && root.getCause() != root) root = root.getCause();
        String msg = error.getMessage();
        String rootMsg = root.getMessage();
        if (msg != null && !msg.isBlank()) return msg;
        if (rootMsg != null && !rootMsg.isBlank()) return root.getClass().getSimpleName() + ": " + rootMsg;
        return root.getClass().getSimpleName() + "（请检查网络/代理或使用 /ccc proxy 配置）";
    }

    static String form(Map<String,String> data) {
        var fields = new StringJoiner("&");
        data.forEach((k,v) -> fields.add(URLEncoder.encode(k, UTF_8) + "=" + URLEncoder.encode(v, UTF_8)));
        return fields.toString();
    }

    static String str(JsonObject o, String key) {
        var value = o.get(key);
        return value == null || value.isJsonNull() ? "" : value.getAsString();
    }

    static String required(JsonObject obj, String key) throws IOException {
        String v = str(obj, key);
        if (v.isBlank()) throw new IOException("OpenAI 应答缺少 " + key);
        return v;
    }

    JsonObject json(HttpRequest request) throws IOException, InterruptedException {
        var res = http.send(request, HttpResponse.BodyHandlers.ofString(UTF_8));
        if (res.statusCode() != 200) throw error(res.statusCode(), res.body());
        return JsonParser.parseString(res.body()).getAsJsonObject();
    }

    JsonObject exchange(Map<String,String> grant) throws IOException, InterruptedException {
        return json(HttpRequest.newBuilder(auth.resolve("/api/accounts/oauth/token"))
            .timeout(Duration.ofSeconds(45)).header("Content-Type","application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString(form(grant))).build());
    }

    static final class ApiError extends IOException {
        final String code;
        ApiError(String code, String message) { super(message); this.code = code; }
        boolean invalidRefresh() { return Set.of("invalid_grant","invalid_refresh_token","token_expired",
            "refresh_token_expired","refresh_token_invalidated","refresh_token_reused").contains(code); }
    }

    static ApiError error(int status, String body) {
        String code = "", detail = "";
        try {
            var obj = JsonParser.parseString(body).getAsJsonObject();
            var e = obj.get("error");
            if (e != null && e.isJsonObject()) {
                code = str(e.getAsJsonObject(), "code");
                detail = str(e.getAsJsonObject(), "message");
            } else if (e != null && e.isJsonPrimitive()) code = e.getAsString();
        } catch (RuntimeException ignored) { /* 代理可能只返回 HTML。 */ }
        if (status == 429) detail += " 用量：https://chatgpt.com/settings/usage";
        return new ApiError(code, "OpenAI HTTP " + status + " " + code + " " + detail.strip());
    }

    List<JsonObject> models(String token) throws IOException, InterruptedException {
        var catalog = json(HttpRequest.newBuilder(api.resolve("models")).timeout(Duration.ofSeconds(45))
            .header("Authorization", "Bearer " + token).build());
        return catalog.getAsJsonArray("models").asList().stream().map(JsonElement::getAsJsonObject)
            .filter(m -> "list".equals(str(m, "visibility"))).toList();
    }

    JsonArray respond(String token, JsonObject request) throws IOException, InterruptedException {
        var res = http.send(HttpRequest.newBuilder(api.resolve("responses"))
            .header("Authorization","Bearer " + token).header("Accept","text/event-stream")
            .header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(JSON.toJson(request)))
            .build(), HttpResponse.BodyHandlers.ofInputStream());
        try (var stream = res.body()) {
            if (res.statusCode() != 200) throw error(res.statusCode(), new String(stream.readNBytes(16_384), UTF_8));
            var reader = new BufferedReader(new InputStreamReader(stream, UTF_8));
            StringBuilder data = new StringBuilder();
            for (String line; (line = reader.readLine()) != null;) {
                if (line.startsWith("data:")) {
                    if (!data.isEmpty()) data.append('\n');
                    data.append(line.substring(5).stripLeading());
                } else if (line.isEmpty() && !data.isEmpty()) {
                    if (data.toString().equals("[DONE]")) break;
                    var event = JsonParser.parseString(data.toString()).getAsJsonObject();
                    data.setLength(0);
                    switch (str(event, "type")) {
                        case "response.completed" -> { return event.getAsJsonObject("response").getAsJsonArray("output"); }
                        case "response.failed" -> throw new IOException("生成失败：" + str(event.getAsJsonObject("response").getAsJsonObject("error"), "message"));
                        case "response.incomplete" -> throw new IOException("生成未完成：" + event.getAsJsonObject("response").get("incomplete_details"));
                        case "error" -> throw new IOException("生成失败：" + str(event, "code") + " " + str(event, "message"));
                    }
                }
            }
        }
        throw new EOFException("未收到 response.completed，本轮未完成。");
    }
}
