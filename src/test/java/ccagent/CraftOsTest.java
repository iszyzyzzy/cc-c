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
        String longFile = "a".repeat(8191) + "仓" + "库".repeat(6000) + "：文件末尾";
        disk.addFile("menu.lua","local _,_,x,y=os.pullEvent('mouse_click'); print('hit '..x..':'..y)");
        disk.addFile("labels","仓库：箱箱");
        disk.addFile("inventory.log", longFile.getBytes(UTF_8));
        disk.addFile("startup.lua", """
            if not fs.exists('hello') then
                shell.run('@防御龙，写 "hello"  保留空格')
                os.reboot()
            end
            shell.run('@小龙, 再读一次')
            shell.run('@小龙, 读完日志和技能附件')
            shell.run('@小龙, 继续')
            shell.run('@小龙, 中断前的操作')
            shell.run('@小龙, 核对上次操作')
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
        Files.writeString(folder.resolve("skills/monitor/notes.md"), longFile);
        Files.writeString(folder.resolve("prompt.md"), "回答时给出文件名。");
        var packets = new CopyOnWriteArrayList<JsonObject>();
        var peer = HttpServer.create(new InetSocketAddress("127.0.0.1",0), 0);
        peer.createContext("/v1/models", x -> {
            var catalog = List.of(Map.of("slug","hidden","visibility","hide"), Map.of("slug","one","visibility","list"), Map.of("slug","two","visibility","list","context_window",272000));
            byte[] body = OpenAI.JSON.toJson(Map.of("models",catalog)).getBytes(UTF_8);
            x.sendResponseHeaders(200,body.length); x.getResponseBody().write(body); x.close();
        });
        peer.createContext("/v1/responses", x -> {
            try (x) {
                if (!"Bearer test-access".equals(x.getRequestHeaders().getFirst("Authorization"))) { x.sendResponseHeaders(401,-1); return; }
                packets.add(JsonParser.parseString(new String(x.getRequestBody().readAllBytes(),UTF_8)).getAsJsonObject());
                int step = packets.size();
                if (step == 13) { x.sendResponseHeaders(503,-1); return; }
                List<?> output = switch (step) {
                    case 1 -> List.of(Map.of("type","reasoning","encrypted_content","opaque","summary",List.of()),
                        call(11,"cc_skill",Map.of("name","monitor","file","SKILL.md","offset",0)),
                        call(12,"cc_lua",Map.of("action","读取","code","assert(fs.open('hello','r'), 'missing')")));
                    case 2 -> List.of(call(13,"cc_lua",Map.of("action","写入","code","local f=assert(fs.open('hello','w')); f.write('42'); f.close(); print('已写入')")),
                        call(14,"cc_remember",Map.of("note","偏好中文界面")));
                    case 4 -> List.of(call(15,"cc_lua",Map.of("action","复查","code","local f=assert(fs.open('hello','r')); local s=f.readAll(); f.close(); return s")));
                    case 5 -> List.of(Map.of("type","reasoning","encrypted_content","a".repeat(100_000),"summary",List.of()),
                        Map.of("type","message","role","assistant","content",List.of(Map.of("type","output_text","text","已复查"))));
                    case 6 -> List.of(call(60,"cc_read",Map.of("path","inventory.log","offset",0)),
                        call(61,"cc_skill",Map.of("name","monitor","file","notes.md","offset",0)),
                        call(62,"cc_lua",Map.of("action","读取","code","write(string.rep('x',24000)); print('end')")));
                    case 7, 8, 9 -> {
                        var prior = packets.getLast().getAsJsonArray("input");
                        var items = new ArrayList<Object>();
                        if (step == 7) items.add(Map.of("type","compaction","encrypted_content","checkpoint"));
                        long cc = result(prior, (step-1)*10).get("next_offset").getAsLong();
                        long skill = result(prior, (step-1)*10+1).get("next_offset").getAsLong();
                        items.add(call(step*10,"cc_read",Map.of("path","inventory.log","offset",cc)));
                        items.add(call(step*10+1,"cc_skill",Map.of("name","monitor","file","notes.md","offset",skill)));
                        if (step == 7) {
                            String id = OpenAI.str(result(prior,62),"text").split("id=")[1];
                            items.add(call(72,"cc_output",Map.of("id",id,"offset",24000)));
                            items.add(call(73,"cc_preview",Map.of("path","menu.lua","event","[\"mouse_click\",1,4,2]")));
                        }
                        yield items;
                    }
                    case 12 -> List.of(call(120,"cc_edit",Map.of("path","labels","old","仓库","replacement","清单")),
                        call(121,"cc_edit",Map.of("path","labels","old","箱","replacement","桶")),
                        call(122,"cc_preview",Map.of("path","menu.lua","event","[]")));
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
            assertEquals(14, packets.size(), display.toString());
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
            for (var packet : packets) {
                var policy = packet.getAsJsonArray("context_management").get(0).getAsJsonObject();
                assertEquals("compaction", OpenAI.str(policy,"type"));
                assertEquals("two".equals(OpenAI.str(packet,"model")) ? 217_600 : 196_608, policy.get("compact_threshold").getAsInt());
            }
            var ccText = new StringBuilder();
            var skillText = new StringBuilder();
            for (int step = 6; step <= 9; step++) {
                var items = packets.get(step).getAsJsonArray("input");
                var cc = result(items, step*10);
                var skill = result(items, step*10+1);
                ccText.append(OpenAI.str(cc,"text"));
                skillText.append(OpenAI.str(skill,"text"));
                assertEquals(step < 9, cc.has("next_offset"));
                assertEquals(step < 9, skill.has("next_offset"));
            }
            assertEquals(longFile, ccText.toString());
            assertEquals(longFile, skillText.toString());
            var before = packets.get(6).getAsJsonArray("input");
            assertTrue(OpenAI.str(result(before,62),"text").contains("id="));
            var checked = packets.get(7).getAsJsonArray("input");
            assertEquals("end\n", OpenAI.str(result(checked,72),"text"));
            assertTrue(OpenAI.str(result(checked,73),"text").contains("hit 4:2"), result(checked,73).toString());
            assertTrue(result(packets.getLast().getAsJsonArray("input"),120).get("ok").getAsBoolean());
            assertFalse(result(packets.getLast().getAsJsonArray("input"),121).get("ok").getAsBoolean());
            assertTrue(OpenAI.str(result(packets.getLast().getAsJsonArray("input"),122),"text").contains("试跑时间到"));
            try (var in = java.nio.channels.Channels.newInputStream(disk.openForRead("labels"))) {
                assertEquals("清单：箱箱",new String(in.readAllBytes(),UTF_8));
            }
            var resumed = packets.getLast().getAsJsonArray("input");
            assertEquals("checkpoint", OpenAI.str(resumed.get(0).getAsJsonObject(),"encrypted_content"));
            assertFalse(resumed.toString().contains("opaque"));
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

    private static Map<String,String> call(int id, String tool, Map<String,?> args) {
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
