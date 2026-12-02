package ccagent;

import com.sun.net.httpserver.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.*;
import java.net.*;
import java.net.http.*;
import java.nio.file.Path;
import java.security.*;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import static ccagent.OpenAI.*;
import static java.nio.charset.StandardCharsets.*;
import static org.junit.jupiter.api.Assertions.*;

class SignInTest {
    @TempDir Path home;
    private static String b64(byte[] bytes) { return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes); }
    private static void respond(HttpExchange x, Object value) throws IOException {
        try (x) {
            byte[] bytes = JSON.toJson(value).getBytes(UTF_8);
            x.sendResponseHeaders(200,bytes.length);
            x.getResponseBody().write(bytes);
        }
    }

    @Test void browserGrantSurvivesRestartAndRefreshRotatesOnce() throws Exception {
        var keys = KeyPairGenerator.getInstance("RSA").generateKeyPair();
        var pub = (RSAPublicKey)keys.getPublic();
        var peer = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        URI base = URI.create("http://127.0.0.1:" + peer.getAddress().getPort() + "/");
        var authRequest = new AtomicReference<Map<String,String>>();
        var exchanges = new CopyOnWriteArrayList<Map<String,String>>();
        var registrations = new ArrayList<String>();
        var wrongNonce = new AtomicBoolean();
        peer.createContext("/.well-known/jwks.json", x -> respond(x, Map.of("keys",List.of(Map.of(
            "kid","k","kty","RSA","e",b64(pub.getPublicExponent().toByteArray()),"n",b64(pub.getModulus().toByteArray()))))));
        peer.createContext("/api/accounts/oauth/token", x -> {
            var grant = SignIn.parseQuery(new String(x.getRequestBody().readAllBytes(),UTF_8));
            exchanges.add(grant);
            if (exchanges.size() == 1) {
                try (x) {
                    byte[] error = "{\"error\":\"invalid_grant\"}".getBytes(UTF_8);
                    x.sendResponseHeaders(400,error.length); x.getResponseBody().write(error);
                }
                return;
            }
            if ("refresh_token".equals(grant.get("grant_type"))) {
                respond(x,Map.of("access_token","renewed","refresh_token","rotated","token_type","Bearer","expires_in",3600));
                return;
            }
            try {
                var header = b64(JSON.toJson(Map.of("kid","k","alg","RS256")).getBytes(UTF_8));
                var claims = b64(JSON.toJson(Map.of("iss",ISSUER,"aud","issued","sub","player","email","player@example.test",
                    "nonce",wrongNonce.get() ? "wrong" : authRequest.get().get("nonce"),"exp",Instant.now().getEpochSecond() + 300)).getBytes(UTF_8));
                var sig = Signature.getInstance("SHA256withRSA");
                sig.initSign(keys.getPrivate()); sig.update((header + "." + claims).getBytes(US_ASCII));
                respond(x,Map.of("id_token",header + "." + claims + "." + b64(sig.sign()),
                    "access_token","first","refresh_token","original","token_type","Bearer","expires_in",0,
                    "scope",authRequest.get().get("scope")));
            } catch (GeneralSecurityException e) { throw new IOException(e); }
        });
        peer.start();
        try (var http = HttpClient.newHttpClient()) {
            var api = new OpenAI(http,base.resolve("v1/"),base);
            var accounts = new Accounts(home,api);
            java.util.function.Consumer<URI> browser = entry -> {
                try {
                    var start = http.send(HttpRequest.newBuilder(entry).build(),HttpResponse.BodyHandlers.discarding());
                    assertEquals(302,start.statusCode());
                    URI url = URI.create(start.headers().firstValue("Location").orElseThrow());
                    assertEquals("/api/accounts/authorize",url.getPath());
                    var q = SignIn.parseQuery(url.getRawQuery()); authRequest.set(q);
                    registrations.add(q.get("client_id"));
                    URI callback = URI.create(q.get("redirect_uri"));
                    assertEquals("127.0.0.1",callback.getHost());
                    var bad = http.send(HttpRequest.newBuilder(URI.create(callback + "?state=wrong")).build(),HttpResponse.BodyHandlers.discarding());
                    assertEquals(400,bad.statusCode());
                    String issued = q.get("client_id").equals("dynamic_agent_client") ? "&client_id=issued" : "";
                    var ok = http.send(HttpRequest.newBuilder(URI.create(callback + "?state=" + q.get("state") + "&code=test-code" + issued)).build(),HttpResponse.BodyHandlers.discarding());
                    assertEquals(200,ok.statusCode());
                } catch (Exception e) { throw new AssertionError(e); }
            };
            SignIn.login(accounts,null,browser);
            assertEquals(List.of("dynamic_agent_client","issued"), registrations);
            var first = exchanges.get(1);
            assertEquals("issued",first.get("client_id"));
            assertEquals("authorization_code",first.get("grant_type"));
            assertEquals(RESOURCE,first.get("resource"));
            assertEquals(authRequest.get().get("redirect_uri"),first.get("redirect_uri"));
            assertEquals(b64(MessageDigest.getInstance("SHA-256").digest(first.get("code_verifier").getBytes(US_ASCII))),
                authRequest.get().get("code_challenge"));
            var next = new Accounts(home,api);
            assertEquals(accounts.host(),next.host());
            assertEquals("issued",next.requireActive());
            try (var exec = Executors.newVirtualThreadPerTaskExecutor()) {
                var a = exec.submit(() -> next.access(next.requireActive()));
                var b = exec.submit(() -> next.access(next.requireActive()));
                assertEquals("renewed",a.get()); assertEquals("renewed",b.get());
            }
            assertEquals(3,exchanges.size());
            assertEquals(Map.of("grant_type","refresh_token","client_id","issued","refresh_token","original","resource",RESOURCE),exchanges.get(2));
            var after = new Accounts(home,api);
            assertEquals("rotated",str(after.profile("issued"),"refresh_token"));
            wrongNonce.set(true);
            assertThrows(IOException.class, () -> SignIn.login(after, after.profile("issued"), browser));
            assertEquals("issued",authRequest.get().get("client_id"));
            assertFalse(authRequest.get().containsKey("agent_name_hint"));
            assertEquals("renewed",after.access("issued"));
        } finally { peer.stop(0); }
    }
}
