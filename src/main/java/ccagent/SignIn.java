package ccagent;

import com.google.gson.*;
import com.sun.net.httpserver.*;
import java.io.*;
import java.math.BigInteger;
import java.net.*;
import java.net.http.HttpRequest;
import java.security.*;
import java.security.spec.RSAPublicKeySpec;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import static ccagent.OpenAI.*;
import static java.nio.charset.StandardCharsets.*;

final class SignIn {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Base64.Decoder B64 = Base64.getUrlDecoder();
    private static final Base64.Encoder URL64 = Base64.getUrlEncoder().withoutPadding();
    private static final String NEW_CLIENT = "dynamic_agent_client";

    private static String random() {
        var bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return URL64.encodeToString(bytes);
    }

    static void login(Accounts accounts, JsonObject previous, Consumer<URI> show) throws Exception {
        String client = previous == null ? NEW_CLIENT : required(previous,"client_id");
        String issued = attempt(accounts, client, previous, show);
        // 授权码只能兑换一次；若已失效，用刚签发的注册重新授权，而不是再注册一个客户端。
        if (issued != null && attempt(accounts, issued, previous, show) != null)
            throw new IOException("授权码未被接受，请重新运行 /ccc login。");
    }

    private static String attempt(Accounts accounts, String client, JsonObject previous, Consumer<URI> show) throws Exception {
        String state = random(), nonce = random(), verifier = random();
        var callback = new CompletableFuture<Map<String,String>>();
        var listener = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
        String base = "http://127.0.0.1:" + listener.getAddress().getPort();
        String redirect = base + "/auth/callback";
        String entry = "/login/" + random();
        var params = new LinkedHashMap<String,String>();
        params.put("client_id", client);
        if (NEW_CLIENT.equals(client)) params.put("agent_name_hint", "ComputerCraft: Codex");
        else if (previous != null && !str(previous,"id_token").isEmpty()) params.put("id_token_hint", str(previous, "id_token"));
        params.put("ext_agent_host_id", accounts.host());
        params.put("response_type","code");
        params.put("redirect_uri", redirect);
        params.put("resource", RESOURCE);
        params.put("scope","openid profile email offline_access resource.invoke chatgpt.tokens.use.direct");
        params.put("state",state);
        params.put("nonce",nonce);
        params.put("code_challenge_method","S256");
        params.put("code_challenge", URL64.encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(US_ASCII))));
        // 游戏只收一次性本地链接，真正的授权地址（可能含身份提示）只交给管理员浏览器。
        listener.createContext(entry, x -> {
            try (x) {
                x.getResponseHeaders().set("Cache-Control","no-store");
                x.getResponseHeaders().set("Location", accounts.api.auth.resolve("/api/accounts/authorize") + "?" + form(params));
                x.sendResponseHeaders(302, -1);
            }
        });
        listener.createContext("/auth/callback", x -> {
            try (x) {
                var q = parseQuery(x.getRequestURI().getRawQuery());
                boolean match = "GET".equals(x.getRequestMethod()) && state.equals(q.get("state"));
                byte[] body = (match ? "请返回 Minecraft 查看登录结果，可以关闭此页。" : "此链接与当前登录请求不匹配。").getBytes(UTF_8);
                x.getResponseHeaders().set("Content-Type","text/plain; charset=utf-8");
                x.getResponseHeaders().set("Cache-Control","no-store");
                x.sendResponseHeaders(match ? 200 : 400, body.length);
                x.getResponseBody().write(body);
                if (match) callback.complete(q);
            }
        });
        Map<String,String> q;
        listener.start();
        try {
            show.accept(URI.create(base + entry));
            q = callback.get(10, TimeUnit.MINUTES);
        } catch (TimeoutException e) { throw new IOException("登录链接已过期，请重新运行 /ccc login"); }
        finally { listener.stop(0); }
        if (q.containsKey("error")) throw new IOException("未获 ChatGPT 授权：" + q.get("error"));
        String issued = q.getOrDefault("client_id", client), code = q.get("code");
        if (issued.isBlank() || NEW_CLIENT.equals(issued) || (!NEW_CLIENT.equals(client) && !issued.equals(client)) || code == null || code.isBlank())
            throw new IOException("授权回调缺少有效的注册 ID 或授权码");
        JsonObject grant;
        try {
            grant = accounts.api.exchange(Map.of("grant_type","authorization_code","client_id",issued,
                "code",code,"code_verifier",verifier,"redirect_uri",redirect,"resource",RESOURCE));
        } catch (ApiError e) {
            if ("invalid_grant".equals(e.code)) return issued;
            throw e;
        }
        var keys = accounts.api.json(HttpRequest.newBuilder(accounts.api.auth.resolve("/.well-known/jwks.json"))
            .timeout(Duration.ofSeconds(30)).build()).getAsJsonArray("keys");
        var identity = verify(required(grant,"id_token"), keys, issued, nonce);
        accounts.accept(issued, required(identity,"sub"), str(identity,"email"), grant);
        return null;
    }

    static Map<String,String> parseQuery(String raw) {
        var q = new HashMap<String,String>();
        if (raw != null) for (String pair : raw.split("&")) {
            var kv = pair.split("=",2);
            if (kv.length == 2) q.put(URLDecoder.decode(kv[0], UTF_8), URLDecoder.decode(kv[1], UTF_8));
        }
        return q;
    }

    private static JsonObject verify(String jwt, JsonArray keys, String client, String nonce) throws Exception {
        String[] parts = jwt.split("\\.", -1);
        if (parts.length != 3) throw new IOException("身份令牌格式无效");
        var head = JsonParser.parseString(new String(B64.decode(parts[0]), UTF_8)).getAsJsonObject();
        if (!"RS256".equals(str(head,"alg"))) throw new IOException("不支持的身份签名算法");
        String kid = required(head, "kid");
        var key = keys.asList().stream().map(JsonElement::getAsJsonObject)
            .filter(k -> kid.equals(str(k,"kid")) && "RSA".equals(str(k,"kty"))).findFirst()
            .orElseThrow(() -> new IOException("未找到 OpenAI 身份签名公钥"));
        var spec = new RSAPublicKeySpec(new BigInteger(1,B64.decode(required(key,"n"))), new BigInteger(1,B64.decode(required(key,"e"))));
        var signer = Signature.getInstance("SHA256withRSA");
        signer.initVerify(KeyFactory.getInstance("RSA").generatePublic(spec));
        signer.update((parts[0] + "." + parts[1]).getBytes(US_ASCII));
        if (!signer.verify(B64.decode(parts[2]))) throw new IOException("身份令牌签名无效");
        var claims = JsonParser.parseString(new String(B64.decode(parts[1]), UTF_8)).getAsJsonObject();
        var aud = claims.get("aud");
        boolean audience = aud != null && (aud.isJsonArray() ? aud.getAsJsonArray().contains(new JsonPrimitive(client)) : client.equals(aud.getAsString()));
        boolean needsAzp = claims.has("azp") || (aud != null && aud.isJsonArray() && aud.getAsJsonArray().size() > 1);
        if (!ISSUER.equals(str(claims,"iss")) || !audience || (needsAzp && !client.equals(str(claims,"azp")))
            || claims.get("exp").getAsLong() <= Instant.now().getEpochSecond() || !nonce.equals(str(claims,"nonce")))
            throw new IOException("身份令牌与本次授权不匹配或已过期");
        return claims;
    }
}
