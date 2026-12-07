package ccagent;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dan200.computercraft.core.ComputerContext;
import dan200.computercraft.core.computer.*;
import dan200.computercraft.core.filesystem.MemoryMount;
import dan200.computercraft.core.metrics.MetricsObserver;
import dan200.computercraft.core.terminal.Terminal;
import java.io.*;
import java.net.*;
import java.net.http.HttpClient;
import com.sun.net.httpserver.HttpServer;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class CraftOsTest {
    @TempDir Path folder;

    @Test void terminalRunsToolsAndResumesWithSharedSettings() throws Exception {
        var rom = new MemoryMount();
        String prefix = "data/computercraft/lua/rom/";
        try (var jar = new JarFile(new File(Computer.class.getProtectionDomain().getCodeSource().getLocation().toURI()))) {
            for (var e : jar.stream().filter(e -> e.getName().startsWith(prefix) && !e.isDirectory()).toList())
                rom.addFile(e.getName().substring(prefix.length()), jar.getInputStream(e).readAllBytes());
        }
        for (String path : List.of("programs/agent.lua", "autorun/cc-c.lua"))
            rom.addFile(path, getClass().getResourceAsStream("/" + prefix + path).readAllBytes());
        var disk = new MemoryMount();
        disk.addFile("startup.lua", """
            if not fs.exists('hello') then
                shell.run('@防御龙，写 "hello"  保留空格')
                os.reboot()
            end
            shell.run('@小龙, 再读一次')
            shell.run('@小龙, 检查五批长输出')
            shell.run('@小龙, 继续')
            local f = assert(fs.open('complete', 'w')); f.close()
            """);
        var env = new GlobalEnvironment() {
            public String getHostString() { return "CC:C"; }
            public String getUserAgent() { return "CC:C"; }
            public MemoryMount getRomMount() { return rom; }
            public InputStream getLuaBios() { return getClass().getResourceAsStream("/data/computercraft/lua/bios.lua"); }
        };
        var context = ComputerContext.builder(env).computerThreads(1).disableHttp().build();
        var screen = new Terminal(80, 19, true);
        var computer = new Computer(context, new ComputerEnvironment() {
            public double getTimeOfDay() { return 12; }
            public int getDay() { return 1; }
            public MetricsObserver getMetrics() { return MetricsObserver.discard(); }
            public MemoryMount createRootMount() { return disk; }
        }, screen, 42);

        var lib = new Library(folder);
        Files.writeString(folder.resolve("prompt.md"), "回答时给出文件名。");
        var packets = new CopyOnWriteArrayList<JsonObject>();
        var peer = HttpServer.create(new InetSocketAddress("127.0.0.1",0), 0);
        peer.createContext("/v1/models", x -> {
            var catalog = List.of(Map.of("slug","hidden","visibility","hide"), Map.of("slug","one","visibility","list"), Map.of("slug","two","visibility","list"));
            byte[] body = OpenAI.JSON.toJson(Map.of("models",catalog)).getBytes(UTF_8);
            x.sendResponseHeaders(200,body.length); x.getResponseBody().write(body); x.close();
        });
        peer.createContext("/v1/responses", x -> {
            try (x) {
                if (!"Bearer test-access".equals(x.getRequestHeaders().getFirst("Authorization"))) { x.sendResponseHeaders(401,-1); return; }
                packets.add(JsonParser.parseString(new String(x.getRequestBody().readAllBytes(),UTF_8)).getAsJsonObject());
                List<?> output = switch (packets.size()) {
                    case 1 -> List.of(Map.of("type","reasoning","encrypted_content","opaque","summary",List.of()),
                        call(11,"cc_skill",Map.of("name","monitor","file","SKILL.md")),
                        call(12,"cc_lua",Map.of("action","读取","code","assert(fs.open('hello','r'), 'missing')")));
                    case 2 -> List.of(call(13,"cc_lua",Map.of("action","写入","code","local f=assert(fs.open('hello','w')); f.write('42'); f.close(); print('已写入')")),
                        call(14,"cc_remember",Map.of("note","偏好中文界面")));
                    case 4 -> List.of(call(15,"cc_lua",Map.of("action","复查","code","local f=assert(fs.open('hello','r')); local s=f.readAll(); f.close(); return s")));
                    case 6 -> java.util.stream.IntStream.range(20, 25).mapToObj(n ->
                        call(n,"cc_lua",Map.of("action","读取","code","write(string.rep('x',24000)); print('end')"))).toList();
                    case 7 -> List.of(Map.of("type","message","role","assistant","content",List.of(Map.of("type","output_text","text","已读完五批，结果被截断。"))));
                    case 8 -> List.of(Map.of("type","reasoning","encrypted_content","a".repeat(96 * 1024),"summary",List.of()),
                        Map.of("type","message","role","assistant","content",List.of(Map.of("type","output_text","text","已检查"))));
                    case 9 -> List.of(Map.of("type","message","role","assistant","content",List.of(Map.of("type","output_text","text","五批检查已完成。"))));
                    default -> List.of(Map.of("type","message","role","assistant","content",List.of(Map.of("type","output_text","text","OK"))));
                };
                String event = OpenAI.JSON.toJson(Map.of("type","response.completed","response",Map.of("output",output)));
                byte[] body = ("data: {\"type\":\"response.created\"}\n\nevent: response.completed\ndata: " + event + "\n\n").getBytes(UTF_8);
                x.getResponseHeaders().set("Content-Type","text/event-stream"); x.sendResponseHeaders(200,body.length); x.getResponseBody().write(body);
            }
        });
        peer.start();
        URI base = URI.create("http://127.0.0.1:" + peer.getAddress().getPort() + "/v1/");
        var accounts = new Accounts(folder.resolve("runtime"),new OpenAI(HttpClient.newHttpClient(),base,base));
        accounts.accept("test-client","subject","player@example.test", OpenAI.JSON.toJsonTree(Map.of(
            "id_token","test-id","access_token","test-access","refresh_token","test-refresh","expires_in",3600,
            "token_type","Bearer","scope","offline_access resource.invoke chatgpt.tokens.use.direct")).getAsJsonObject());
        var service = new Service(lib, accounts, folder.resolve("world/cc-c/conversations"));
        var api = new ComputerAgent(service, 42, (event, args) -> {
            if ("done".equals(args[1]) && service.trigger.equals("@防御龙")) {
                service.trigger = "@小龙";
                try { lib.set("model", "two"); } catch (IOException e) { throw new UncheckedIOException(e); }
            }
            computer.queueEvent(event, args);
        });
        computer.addApi(api);
        try {
            computer.turnOn();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(25);
            while (!disk.exists("complete") && System.nanoTime() < deadline) {
                computer.tick();
                Thread.sleep(10);
            }
            StringBuilder display = new StringBuilder();
            for (int i = 0; i < 19; i++) display.append(screen.getLine(i)).append('\n');
            assertTrue(disk.exists("complete") && disk.exists("hello"), display.toString());
            assertEquals(10, packets.size(), display.toString());
            var first = packets.getFirst();
            assertEquals("one",OpenAI.str(first,"model"));
            assertFalse(first.get("store").getAsBoolean()); assertTrue(first.get("stream").getAsBoolean());
            assertEquals("namespace", first.getAsJsonArray("tools").get(0).getAsJsonObject().get("type").getAsString());
            String text = first.getAsJsonArray("input").get(0).getAsJsonObject().get("content").getAsString();
            assertTrue(text.endsWith("写 \"hello\"  保留空格"));
            var resume = packets.get(3);
            assertEquals("two", OpenAI.str(resume,"model"));
            assertTrue(OpenAI.str(resume,"instructions").contains("偏好中文界面"));
            assertTrue(OpenAI.str(resume,"instructions").contains("回答时给出文件名"));
            var history = packets.get(4).getAsJsonArray("input");
            assertEquals("opaque", history.get(1).getAsJsonObject().get("encrypted_content").getAsString());
            assertTrue(result(history, 11).toString().contains("peripheral.find"));
            assertFalse(result(history, 12).get("ok").getAsBoolean());
            assertTrue(result(history, 13).toString().contains("已写入"));
            assertEquals("42\n", OpenAI.str(result(history, 15),"text"));
            var compression = packets.get(6);
            assertFalse(compression.has("tools"));
            assertEquals("two", OpenAI.str(compression,"model"));
            String transcript = compression.getAsJsonArray("input").get(0).getAsJsonObject().get("content").getAsString();
            var summarized = JsonParser.parseString(transcript).getAsJsonArray();
            for (int n = 20; n < 25; n++) assertTrue(OpenAI.str(result(summarized, n),"text").endsWith("[输出已截断]"));
            var compact = packets.get(7).getAsJsonArray("input");
            assertEquals(2, compact.size());
            assertTrue(compact.get(0).toString().contains("已读完五批"));
            assertTrue(compact.get(1).toString().contains("检查五批长输出"));
            assertTrue(packets.get(8).toString().contains("已检查"));
            assertFalse(packets.get(8).toString().contains("encrypted_content"));
            var resumed = packets.getLast().getAsJsonArray("input");
            assertEquals(2, resumed.size());
            assertTrue(resumed.get(0).toString().contains("五批检查已完成"));
            assertTrue(resumed.get(1).toString().contains("继续"));
            var saved = new ConversationFile(service.conversations.resolve("42.json"));
            assertTrue(saved.read().history().toString().contains("继续"));
            new ComputerAgent(service, 43, computer::queueEvent).reset();
            assertNotNull(saved.read());
            api.reset();
            assertNull(saved.read());
            assertTrue(lib.instructions().contains("偏好中文界面"));
        } finally {
            computer.unload();
            api.shutdown();
            service.close();
            peer.stop(0);
            context.ensureClosed(5, TimeUnit.SECONDS);
        }
    }

    private static Map<String,String> call(int id, String tool, Map<String,String> args) {
        return Map.of("type","function_call","namespace","craftos","name",tool,"call_id","call_" + id,"arguments",OpenAI.JSON.toJson(args));
    }

    private static JsonObject result(com.google.gson.JsonArray items, int id) {
        for (var el : items) {
            var item = el.getAsJsonObject();
            if ("function_call_output".equals(OpenAI.str(item,"type")) && ("call_" + id).equals(OpenAI.str(item,"call_id")))
                return JsonParser.parseString(OpenAI.str(item,"output")).getAsJsonObject();
        }
        throw new AssertionError("缺少工具回执 " + id);
    }
}
