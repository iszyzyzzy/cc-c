package ccagent;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** 每个活动请求独占一条 stdio 连接；不同电脑的工具调用不会串线。 */
final class Codex implements AutoCloseable {
    static final Gson JSON = new Gson();
    private final Runnable disconnect;
    private final Runnable finish;
    private final BufferedReader input;
    private final BufferedWriter output;
    private final Deque<JsonObject> pending = new ArrayDeque<>();
    private int id;

    Codex(InputStream in, OutputStream out, Runnable disconnect, Runnable finish) {
        this.disconnect = disconnect;
        this.finish = finish;
        input = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        output = new BufferedWriter(new OutputStreamWriter(out, StandardCharsets.UTF_8));
    }

    static Codex open(Path home) throws IOException {
        Path work = Files.createDirectories(home.resolve("work"));
        String exe = System.getenv().getOrDefault("CCAGENT_CODEX", "codex");
        var pb = new ProcessBuilder(exe, "app-server", "--listen", "stdio://",
            "-c", "forced_login_method=\"chatgpt\"", "--disable", "shell_tool", "--disable", "view_image",
            "--disable", "apps", "--disable", "plugins", "--disable", "hooks");
        pb.directory(work.toFile());
        pb.environment().put("CODEX_HOME", home.toAbsolutePath().toString());
        pb.redirectError(ProcessBuilder.Redirect.INHERIT);
        try {
            var process = pb.start();
            return new Codex(process.getInputStream(), process.getOutputStream(), process::destroyForcibly, () -> {
                try {
                    if (!process.waitFor(2, TimeUnit.SECONDS)) process.destroyForcibly();
                } catch (InterruptedException e) {
                    process.destroyForcibly();
                    Thread.currentThread().interrupt();
                }
            });
        }
        catch (IOException e) {
            throw new IOException("无法启动 Codex。请安装官方 CLI，或用 CCAGENT_CODEX 指定原生可执行文件。", e);
        }
    }

    void initialize() throws IOException {
        request("initialize", Map.of("clientInfo", Map.of("name","cc_agent","version","0.1.0"),
            "capabilities", Map.of("experimentalApi", true)));
        send(Map.of("method", "initialized"));
    }

    void requireChatGPT() throws IOException {
        var account = request("account/read", Map.of()).get("account");
        if (account == null || !account.isJsonObject() || !"chatgpt".equals(str(account.getAsJsonObject(), "type")))
            throw new IOException("服务端尚未用 ChatGPT 登录。请管理员运行 /ccc login");
    }

    JsonObject request(String method, Object params) throws IOException {
        int expected = ++id;
        send(Map.of("id", expected, "method", method, "params", params));
        while (true) {
            var msg = read();
            if (msg.has("method")) { pending.add(msg); continue; }
            if (msg.get("id").getAsInt() != expected) throw new IOException("Codex 应答序号不匹配：" + method);
            if (msg.has("error")) throw new IOException(str(msg.getAsJsonObject("error"), "message"));
            return msg.getAsJsonObject("result");
        }
    }

    JsonObject next() throws IOException { return pending.isEmpty() ? read() : pending.remove(); }

    void reply(JsonElement id, boolean ok, String value) throws IOException {
        send(Map.of("id", id, "result", Map.of("success", ok, "contentItems",
            List.of(Map.of("type", "inputText", "text", value)))));
    }

    void unsupported(JsonObject msg) throws IOException {
        if (msg.has("id")) send(Map.of("id", msg.get("id"), "error",
            Map.of("code", -32601, "message", "CC Agent 不提供此方法：" + str(msg,"method"))));
    }

    private JsonObject read() throws IOException {
        String line = input.readLine();
        if (line == null) throw new EOFException("Codex 连接已关闭，请查看服务端日志。");
        return JsonParser.parseString(line).getAsJsonObject();
    }

    private void send(Object packet) throws IOException {
        output.write(JSON.toJson(packet));
        output.newLine();
        output.flush();
    }

    static String str(JsonObject obj, String key) {
        var el = obj.get(key);
        return el == null || el.isJsonNull() ? "" : el.getAsString();
    }

    void abort() { disconnect.run(); }

    @Override public void close() {
        // 正常结束先送 EOF，让 Codex 落盘这轮对话，下一次呼叫才能接着做。
        try { output.close(); }
        catch (IOException ignored) { /* 子进程可能已在取消时退出。 */ }
        finish.run();
        try { input.close(); } catch (IOException ignored) {}
    }
}
