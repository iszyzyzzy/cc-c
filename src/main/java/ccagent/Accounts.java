package ccagent;

import com.google.gson.*;
import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.*;
import java.time.Instant;
import java.util.*;
import static ccagent.OpenAI.*;
import static java.nio.file.StandardCopyOption.*;

/** 所有游戏电脑共用当前账号；每个注册独立轮换自己的 refresh token。 */
final class Accounts {
    final OpenAI api;
    private final Path file;
    private volatile JsonObject db;

    Accounts(Path home, OpenAI api) throws IOException {
        this.api = api;
        file = Files.createDirectories(home).resolve("chatgpt.json");
        if (Files.exists(file)) db = JsonParser.parseString(Files.readString(file)).getAsJsonObject();
        else {
            var initial = new JsonObject();
            initial.addProperty("host", "urn:uuid:" + UUID.randomUUID());
            initial.add("profiles", new JsonArray());
            save(initial);
        }
    }

    String host() { return str(db, "host"); }
    String active() { return str(db, "active"); }
    List<JsonObject> profiles() { return db.getAsJsonArray("profiles").asList().stream().map(JsonElement::getAsJsonObject).toList(); }

    JsonObject profile(String client) {
        return profiles().stream().filter(p -> client.equals(str(p, "client_id"))).findFirst().orElse(null);
    }

    String requireActive() throws IOException {
        String client = active();
        if (client.isEmpty() || !profile(client).has("access_token")) throw new IOException("服务端尚未用 ChatGPT 登录。请管理员运行 /ccc login");
        return client;
    }

    synchronized String access(String client) throws IOException, InterruptedException {
        if (!requireActive().equals(client)) throw new IOException("已切换 ChatGPT 账号，请重新发起任务");
        var profile = profile(client);
        long now = Instant.now().getEpochSecond();
        if (now + 30 < profile.get("expires_at").getAsLong())
            return required(profile, "access_token");
        var updated = profile.deepCopy();
        JsonObject response;
        try {
            response = api.exchange(Map.of("grant_type","refresh_token","client_id",client,
                "refresh_token",required(profile,"refresh_token"),"resource",RESOURCE));
        } catch (ApiError e) {
            if (!e.invalidRefresh()) throw e;
            for (String key : List.of("access_token","refresh_token","id_token")) updated.remove(key);
            put(updated);
            throw new IOException("ChatGPT 授权已失效，请管理员重新运行 /ccc login", e);
        }
        updateTokens(updated, response);
        put(updated);
        return required(updated, "access_token");
    }

    synchronized void accept(String client, String subject, String email, JsonObject grant) throws IOException {
        var known = profile(client);
        if (known != null && !subject.equals(str(known, "subject"))) throw new IOException("该注册的登录账号不匹配");
        var p = new JsonObject();
        p.addProperty("client_id", client);
        p.addProperty("subject", subject);
        p.addProperty("email", email);
        p.addProperty("id_token", required(grant, "id_token"));
        updateTokens(p, grant);
        put(p);
    }

    private static void updateTokens(JsonObject p, JsonObject grant) throws IOException {
        if (!"Bearer".equalsIgnoreCase(required(grant, "token_type"))) throw new IOException("不支持该令牌类型");
        String scope = grant.has("scope") ? str(grant, "scope") : str(p, "scope");
        if (!Arrays.asList(scope.split("\\s+")).containsAll(List.of("resource.invoke","chatgpt.tokens.use.direct","offline_access")))
            throw new IOException("尚未授权使用 ChatGPT 套餐，请重新登录并同意使用套餐。");
        p.addProperty("scope", scope);
        p.addProperty("access_token", required(grant, "access_token"));
        p.addProperty("refresh_token", required(grant, "refresh_token"));
        p.addProperty("expires_at", Instant.now().getEpochSecond() + Long.parseLong(required(grant, "expires_in")));
    }

    private void put(JsonObject profile) throws IOException {
        var next = db.deepCopy();
        String client = str(profile, "client_id");
        var all = next.getAsJsonArray("profiles");
        int i = 0;
        while (i < all.size() && !client.equals(str(all.get(i).getAsJsonObject(), "client_id"))) i++;
        if (i == all.size()) all.add(profile); else all.set(i, profile);
        next.addProperty("active", client);
        save(next);
    }

    private void save(JsonObject next) throws IOException {
        Path dir = file.getParent();
        boolean posix = Files.getFileAttributeView(dir, PosixFileAttributeView.class) != null;
        Path tmp = posix ? Files.createTempFile(dir, ".login-", ".tmp",
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
            : Files.createTempFile(dir, ".login-", ".tmp");
        try {
            if (!posix) {
                var acl = Files.getFileAttributeView(tmp, AclFileAttributeView.class);
                acl.setAcl(List.of(AclEntry.newBuilder().setType(AclEntryType.ALLOW)
                    .setPrincipal(acl.getOwner()).setPermissions(EnumSet.allOf(AclEntryPermission.class)).build()));
            }
            Files.writeString(tmp, JSON.toJson(next));
            Files.move(tmp, file, ATOMIC_MOVE, REPLACE_EXISTING);
            db = next;
        } finally { Files.deleteIfExists(tmp); }
    }
}
