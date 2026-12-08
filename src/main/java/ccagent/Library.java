package ccagent;

import java.io.IOException;
import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Properties;

final class Library {
    final Path dir;
    private final Path skills;
    private final Path memory;

    Library(Path dir) throws IOException {
        this.dir = dir;
        skills = Files.createDirectories(dir.resolve("skills"));
        memory = dir.resolve("memory.md");
        if (Files.notExists(memory)) Files.writeString(memory, "");
        if (Files.notExists(dir.resolve("prompt.md")))
            Files.writeString(dir.resolve("prompt.md"), "用玩家的语言简明回答；做完后告诉玩家怎么使用。\n");
        Path sample = skills.resolve("monitor/SKILL.md");
        if (Files.notExists(dir.resolve("settings.properties"))) {
            if (Files.notExists(sample)) {
                Files.createDirectories(sample.getParent());
                try (var in = Library.class.getResourceAsStream("/defaults/monitor.md")) {
                    Files.copy(in, sample);
                }
            }
            Files.writeString(dir.resolve("settings.properties"), "trigger=@防御龙\nmodel=default\neffort=default\nproxy=auto\n");
        }
    }

    synchronized Properties settings() throws IOException {
        var p = new Properties();
        try (Reader r = Files.newBufferedReader(dir.resolve("settings.properties"))) { p.load(r); }
        return p;
    }

    synchronized String proxy() {
        try { return settings().getProperty("proxy", "auto"); }
        catch (IOException e) { return "auto"; }
    }

    synchronized void set(String key, String value) throws IOException {
        var p = settings();
        p.setProperty(key, value);
        if (key.equals("model")) p.setProperty("effort", "default");
        try (var out = Files.newBufferedWriter(dir.resolve("settings.properties"))) { p.store(out, null); }
    }

    String instructions() throws IOException {
        List<String> names;
        try (var entries = Files.list(skills)) {
            names = entries.filter(p -> Files.isRegularFile(p.resolve("SKILL.md")))
                .map(p -> p.getFileName().toString()).sorted().toList();
        }
        return """
            你正在 Minecraft 的 CC:Tweaked 电脑上工作。用 cc_lua 在当前电脑实际执行任务，查看结果并修正。
            只有这台 CraftOS 电脑是任务目标。使用 CC 的 fs、peripheral、turtle 等 API；相对路径用 shell.resolve 解析。
            不要猜测附件、文件或运行结果。cc_lua 会捕获 print 和返回值；用 loadfile(path, "t", _ENV)() 验证脚本时也能看到它的打印输出。
            中断后先检查未确认动作的实际结果，不直接重做。局部修改用 cc_edit；终端界面用 cc_preview 试跑。
            每次工具调用给玩家一句简短的动作说明。不要让交互程序或永久循环阻塞工具；写好后做一次有界验证，告诉玩家启动命令。
            读本机长文本用 cc_read；读技能用 cc_skill，从 SKILL.md 开始。有 next_offset 时可直接续读。
            只找某段内容时，用 cc_lua 的 fs.find 定位文件、用 readLine 和 string.find 筛选匹配行。不要把整个文件打印到终端。
            只有玩家明确要求跨电脑记住某事时才用 cc_remember；
            不保存账号信息、临时任务和某台电脑的局部状态。全局记忆是共享笔记。
            """ + "\n额外提示词：\n" + Files.readString(dir.resolve("prompt.md"))
            + "\n可用技能：" + String.join("、", names)
            + "\n全局记忆：\n" + readMemory();
    }

    AgentTurn.Result skill(String name, String file, long offset) throws IOException {
        if (name.isBlank() || name.contains("/") || name.contains("\\") || name.equals(".") || name.equals(".."))
            throw new IOException("无效的技能名");
        Path folder = skills.resolve(name).normalize();
        Path path = folder.resolve(file).normalize();
        if (!folder.getParent().equals(skills) || !path.startsWith(folder)
            || !Files.isRegularFile(folder.resolve("SKILL.md")) || !Files.isRegularFile(path))
            throw new IOException("找不到技能文件：" + name + "/" + file);
        try (var in = java.nio.channels.FileChannel.open(path)) {
            in.position(offset);
            var page = java.nio.ByteBuffer.allocate(TextPage.SIZE + 1);
            while (page.hasRemaining() && in.read(page) != -1) {}
            return TextPage.decode(offset, page.flip());
        }
    }

    private synchronized String readMemory() throws IOException { return Files.readString(memory); }

    synchronized String remember(String note) throws IOException {
        note = note.strip().replaceAll("\\s+", " ");
        if (note.isEmpty() || note.length() > 500) throw new IOException("共享笔记须为 1–500 个字符");
        String line = "- " + note;
        String before = readMemory();
        if (before.lines().noneMatch(line::equals))
            Files.writeString(memory, (before.isEmpty() || before.endsWith("\n") ? "" : "\n") + line + "\n", StandardOpenOption.APPEND);
        return "已记入共享笔记";
    }
}
