package ccagent;

import com.mojang.brigadier.arguments.StringArgumentType;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.neoforge.event.server.ServerAboutToStartEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import dan200.computercraft.api.ComputerCraftAPI;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;
import static net.minecraft.commands.Commands.*;
import static ccagent.Codex.str;

@Mod("ccagent")
public final class CCCodex {
    private static volatile Service service;
    private static final AtomicBoolean loginPending = new AtomicBoolean();

    public CCCodex() {
        ComputerCraftAPI.registerAPIFactory(c -> new ComputerAgent(service, c::queueEvent));
        NeoForge.EVENT_BUS.addListener(CCCodex::start);
        NeoForge.EVENT_BUS.addListener(CCCodex::commands);
        NeoForge.EVENT_BUS.addListener((ServerStoppingEvent event) -> service.close());
    }

    private static void start(ServerAboutToStartEvent event) {
        try {
            var library = new Library(FMLPaths.CONFIGDIR.get().resolve("cc-c"));
            var home = FMLPaths.GAMEDIR.get().resolve("cc-c-runtime").toAbsolutePath();
            service = new Service(library, () -> Codex.open(home));
        } catch (IOException e) { throw new UncheckedIOException(e); }
    }

    private static void commands(RegisterCommandsEvent event) {
        var root = literal("ccc").requires(s -> s.hasPermission(2)).executes(c -> {
            try {
                var p = service.library.settings();
                return say(c.getSource(), "触发词 " + service.trigger + "  模型 " + p.getProperty("model") + "  推理 " + p.getProperty("effort"));
            } catch (IOException e) { return say(c.getSource(), e.getMessage()); }
        });
        for (String key : new String[]{"trigger","model","effort"}) {
            root.then(literal(key).then(argument("value", StringArgumentType.greedyString()).executes(c -> {
                var value = StringArgumentType.getString(c, "value").strip();
                if (value.isEmpty() || value.codePoints().anyMatch(Character::isWhitespace))
                    return say(c.getSource(), "请输入一个不含空格的值。");
                if (!key.equals("trigger") && !value.equals("default")) return manage(c.getSource(), key, value);
                try {
                    service.library.set(key, value);
                    if (key.equals("trigger")) service.trigger = value;
                    return say(c.getSource(), key + " = " + value + (key.equals("model") ? "，推理强度已恢复为模型默认值。" : ""));
                } catch (IOException e) { return say(c.getSource(), e.getMessage()); }
            })));
        }
        for (String action : new String[]{"login","models"})
            root.then(literal(action).executes(c -> manage(c.getSource(), action, "")));
        event.getDispatcher().register(root);
    }

    private static int say(CommandSourceStack source, String text) {
        source.sendSuccess(() -> Component.literal(text), false);
        return 1;
    }

    private static int manage(CommandSourceStack source, String action, String value) {
        var host = service;
        boolean login = action.equals("login");
        if (login && !loginPending.compareAndSet(false, true)) return say(source, "已有登录请求，请完成浏览器授权。");
        Thread.ofVirtual().name("cc-c-admin").start(() -> {
            try {
                var rpc = host.connect();
                try (rpc) {
                    rpc.initialize();
                    if (login) login(source, rpc);
                    else {
                        rpc.requireChatGPT();
                        var models = AgentTurn.models(rpc);
                        if (action.equals("models")) {
                            reply(source, models.stream().map(m -> str(m, "model")).collect(Collectors.joining(", ")));
                        } else if (action.equals("model")) {
                            AgentTurn.select(models, value);
                            host.library.set("model", value);
                            reply(source, "模型：" + value + "，推理强度使用模型默认值。");
                        } else {
                            var current = AgentTurn.select(models, host.library.settings().getProperty("model", "default"));
                            var levels = current.getAsJsonArray("supportedReasoningEfforts").asList().stream()
                                .map(e -> str(e.getAsJsonObject(), "reasoningEffort")).toList();
                            if (!levels.contains(value)) throw new IOException("这个模型支持的推理强度：" + String.join(" / ", levels));
                            host.library.set("effort", value);
                            reply(source, "推理强度：" + value);
                        }
                    }
                } finally { host.release(rpc); }
            } catch (Exception e) { reply(source, "CC:C：" + e.getMessage()); }
            finally { if (login) loginPending.set(false); }
        });
        return say(source, login ? "正在请求 ChatGPT 设备登录…" : "正在读取账号可用模型…");
    }

    private static void reply(CommandSourceStack source, String text) {
        source.getServer().execute(() -> say(source, text));
    }

    private static void login(CommandSourceStack source, Codex rpc) throws IOException {
        var result = rpc.request("account/login/start", Map.of("type", "chatgptDeviceCode"));
        String url = str(result,"verificationUrl"), code = str(result,"userCode");
        source.getServer().execute(() -> source.sendSuccess(() -> Component.literal("登录 ChatGPT：")
            .append(Component.literal(url).withStyle(s -> s.withUnderlined(true).withClickEvent(new ClickEvent(ClickEvent.Action.OPEN_URL, url))))
            .append("  设备码：" + code), false));
        while (true) {
            var msg = rpc.next();
            if (!"account/login/completed".equals(str(msg,"method"))) { rpc.unsupported(msg); continue; }
            var p = msg.getAsJsonObject("params");
            if (!str(result,"loginId").equals(str(p,"loginId"))) continue;
            if (!p.get("success").getAsBoolean()) throw new IOException(str(p,"error"));
            rpc.requireChatGPT();
            reply(source, "ChatGPT 已登录，可从 CC 终端发起任务。");
            return;
        }
    }
}
