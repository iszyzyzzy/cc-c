package ccagent;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dan200.computercraft.core.ComputerContext;
import dan200.computercraft.core.computer.*;
import dan200.computercraft.core.filesystem.MemoryMount;
import dan200.computercraft.core.metrics.MetricsObserver;
import dan200.computercraft.core.terminal.Terminal;
import java.io.*;
import java.nio.file.*;
import java.util.List;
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
            shell.run('@防御龙，写 "hello"  保留空格')
            shell.run('@小龙, 再读一次')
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
        var wire = new ByteArrayOutputStream();
        String prefixReplies = """
            {"id":1,"result":{}}
            {"id":2,"result":{"account":{"type":"chatgpt"}}}
            {"id":3,"result":{"data":[{"model":"one","isDefault":true,"defaultReasoningEffort":"medium"},{"model":"two","isDefault":false,"defaultReasoningEffort":"high"}]}}
            {"id":4,"result":{"thread":{"id":"t"}}}
            {"id":5,"result":{"turn":{"id":"u"}}}
            """;
        String first = toolCall(11, "cc_skill", "{\"name\":\"monitor\",\"file\":\"SKILL.md\"}")
            + toolCall(12, "cc_lua", "{\"action\":\"读取\",\"code\":\"assert(fs.open('hello','r'), 'missing')\"}")
            + toolCall(13, "cc_lua", "{\"action\":\"写入\",\"code\":\"local f=assert(fs.open('hello','w')); f.write('42'); f.close(); print('已写入')\"}")
            + toolCall(14, "cc_remember", "{\"note\":\"偏好中文界面\"}");
        String second = toolCall(15, "cc_lua", "{\"action\":\"复查\",\"code\":\"local f=assert(fs.open('hello','r')); local s=f.readAll(); f.close(); return s\"}");
        String finish = """
            {"method":"item/completed","params":{"turnId":"u","item":{"type":"agentMessage","text":"OK"}}}
            {"method":"turn/completed","params":{"turn":{"id":"u","status":"completed"}}}
            """;
        var service = new Service(lib, () -> new Codex(new ByteArrayInputStream(
            (prefixReplies + (wire.size() == 0 ? first : second) + finish).getBytes(UTF_8)), wire, () -> {}, () -> {}));
        var api = new ComputerAgent(service, (event, args) -> {
            if ("done".equals(args[1]) && service.trigger.equals("@防御龙")) {
                service.trigger = "@小龙";
                try { lib.set("model", "two"); } catch (IOException e) { throw new UncheckedIOException(e); }
            }
            computer.queueEvent(event, args);
        });
        computer.addApi(api);
        try {
            computer.turnOn();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
            while (!disk.exists("complete") && System.nanoTime() < deadline) {
                computer.tick();
                Thread.sleep(10);
            }
            StringBuilder display = new StringBuilder();
            for (int i = 0; i < 19; i++) display.append(screen.getLine(i)).append('\n');
            var packets = wire.toString(UTF_8).lines().map(s -> JsonParser.parseString(s).getAsJsonObject()).toList();
            assertTrue(disk.exists("complete") && disk.exists("hello"), display.toString());
            var turns = packets.stream().filter(p -> "turn/start".equals(Codex.str(p,"method"))).toList();
            assertEquals(2, turns.size(), display.toString());
            String text = turns.getFirst().getAsJsonObject("params").getAsJsonArray("input").get(0).getAsJsonObject().get("text").getAsString();
            assertTrue(text.endsWith("写 \"hello\"  保留空格"));
            var resume = packets.stream().filter(p -> "thread/resume".equals(Codex.str(p,"method"))).findFirst().orElseThrow().getAsJsonObject("params");
            assertEquals("t", Codex.str(resume,"threadId"));
            assertEquals("two", Codex.str(resume,"model"));
            assertTrue(Codex.str(resume,"developerInstructions").contains("偏好中文界面"));
            assertTrue(Codex.str(resume,"developerInstructions").contains("回答时给出文件名"));
            assertTrue(result(packets, 11).toString().contains("peripheral.find"));
            assertFalse(result(packets, 12).get("success").getAsBoolean());
            assertTrue(result(packets, 13).toString().contains("已写入"));
            assertEquals("42\n", result(packets, 15).getAsJsonArray("contentItems").get(0).getAsJsonObject().get("text").getAsString());
        } finally {
            computer.unload();
            api.shutdown();
            service.close();
            context.ensureClosed(5, TimeUnit.SECONDS);
        }
    }

    private static String toolCall(int id, String tool, String args) {
        return "{\"id\":" + id + ",\"method\":\"item/tool/call\",\"params\":{\"threadId\":\"t\",\"turnId\":\"u\",\"tool\":\"" + tool + "\",\"arguments\":" + args + "}}\n";
    }

    private static JsonObject result(List<JsonObject> packets, int id) {
        return packets.stream().filter(p -> p.has("result") && p.get("id").getAsInt() == id).findFirst().orElseThrow().getAsJsonObject("result");
    }
}
