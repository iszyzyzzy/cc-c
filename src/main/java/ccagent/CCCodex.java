package ccagent;

import com.mojang.logging.LogUtils;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.storage.LevelResource;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.neoforge.event.server.ServerAboutToStartEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import dan200.computercraft.api.ComputerCraftAPI;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.stream.Collectors;
import static net.minecraft.commands.Commands.*;
import static ccagent.OpenAI.str;

@Mod("ccagent")
public final class CCCodex {
    private static final org.slf4j.Logger LOG = LogUtils.getLogger();
    private static volatile Service service;

    public CCCodex() {
        ComputerCraftAPI.registerAPIFactory(c -> new ComputerAgent(service, c.getID(), c::queueEvent));
        NeoForge.EVENT_BUS.addListener(CCCodex::start);
        NeoForge.EVENT_BUS.addListener(CCCodex::commands);
        NeoForge.EVENT_BUS.addListener((ServerStoppingEvent event) -> service.close());
    }

    private static void start(ServerAboutToStartEvent event) {
        try {
            var library = new Library(FMLPaths.CONFIGDIR.get().resolve("cc-c"));
            var home = FMLPaths.GAMEDIR.get().resolve("cc-c-runtime").toAbsolutePath();
            var world = event.getServer().getWorldPath(LevelResource.ROOT);
            service = new Service(library, new Accounts(home, OpenAI.production(library::proxy)),
                world.resolve("cc-c/conversations"));
        } catch (IOException e) { throw new UncheckedIOException(e); }
    }

    private static void commands(RegisterCommandsEvent event) {
        var root = literal("ccc").requires(s -> s.hasPermission(2)).executes(c -> {
            try {
                var p = service.library.settings();
                var profile = service.accounts.profile(service.accounts.active());
                String account = profile == null || !profile.has("access_token") ? "未登录，使用 /ccc login" :
                    "使用 ChatGPT 套餐：" + str(profile,"email") + "  https://chatgpt.com/settings/usage";
                return say(c.getSource(), "触发词 " + service.trigger + "  模型 " + p.getProperty("model")
                    + "  压缩阈值 " + p.getProperty("context","auto") + "  推理 " + p.getProperty("effort") + "  代理 " + p.getProperty("proxy", "auto") + "\n" + account);
            } catch (IOException e) { return say(c.getSource(), OpenAI.describe(e)); }
        });
        for (String key : new String[]{"trigger","model","effort","proxy","context"}) {
            root.then(literal(key).then(argument("value", StringArgumentType.greedyString()).executes(c -> {
                var value = StringArgumentType.getString(c, "value").strip();
                if (value.isEmpty() || value.codePoints().anyMatch(Character::isWhitespace))
                    return say(c.getSource(), "请输入一个不含空格的值。");
                if (key.equals("proxy")) {
                    if (!value.equalsIgnoreCase("auto") && !value.equalsIgnoreCase("direct") && !value.equalsIgnoreCase("none")
                        && Proxies.parseAddress(value, true).isEmpty())
                        return say(c.getSource(), "代理格式须为 auto、direct 或 http://host:port（例如 http://127.0.0.1:10808）。");
                    try {
                        service.library.set("proxy", value);
                        return say(c.getSource(), "proxy = " + value);
                    } catch (IOException e) { return say(c.getSource(), OpenAI.describe(e)); }
                }
                if (key.equals("context") && !value.equals("auto") && (!value.matches("[1-9][0-9]{0,8}") || Integer.parseInt(value) < 1024))
                    return say(c.getSource(), "请输入 auto 或至少 1024 的 token 数。");
                if (!key.equals("context") && !key.equals("trigger") && !value.equals("default")) return manage(c.getSource(), key, value);
                try {
                    service.library.set(key, value);
                    if (key.equals("trigger")) service.trigger = value;
                    return say(c.getSource(), key + " = " + value + (key.equals("model") ? "，推理强度已恢复为模型默认值。" : ""));
                } catch (IOException e) { return say(c.getSource(), OpenAI.describe(e)); }
            })));
        }
        root.then(literal("login").executes(c -> manage(c.getSource(), "login", ""))
            .then(argument("account", StringArgumentType.word()).executes(c ->
                manage(c.getSource(), "login", StringArgumentType.getString(c,"account")))));
        root.then(literal("models").executes(c -> manage(c.getSource(), "models", "")));
        root.then(literal("accounts").executes(c -> {
            var accounts = service.accounts;
            var profiles = accounts.profiles();
            if (profiles.isEmpty()) return say(c.getSource(), "请用 /ccc login 连接 ChatGPT。");
            for (int i = 0; i < profiles.size(); i++) {
                var p = profiles.get(i);
                say(c.getSource(), (i + 1) + "  " + str(p,"email") + (accounts.active().equals(str(p,"client_id")) ? "（当前）" : ""));
            }
            return 1;
        }));
        event.getDispatcher().register(root);
    }

    private static int say(CommandSourceStack source, String text) {
        source.sendSuccess(() -> Component.literal(text), false);
        return 1;
    }

    private static int manage(CommandSourceStack source, String action, String value) {
        var host = service;
        boolean login = action.equals("login");
        if (login && !host.loginPending.compareAndSet(false, true)) return say(source, "已有登录请求，请完成浏览器授权。");
        Thread.ofVirtual().name("cc-c-admin").start(() -> {
            try {
                host.enter();
                var accounts = host.accounts;
                if (login) {
                    JsonObject previous = accounts.profile(accounts.active());
                    if ("new".equals(value)) previous = null;
                    else if (!value.isEmpty()) {
                        var profiles = accounts.profiles();
                        if (!value.matches("[1-9][0-9]{0,8}") || Integer.parseInt(value) > profiles.size())
                            throw new IOException("请用 /ccc accounts 查看账号编号，或用 /ccc login new 添加账号。");
                        previous = profiles.get(Integer.parseInt(value) - 1);
                    }
                    SignIn.login(accounts, previous, url -> source.getServer().execute(() -> source.sendSuccess(() ->
                        Component.literal("Continue with ChatGPT").withStyle(s -> s.withUnderlined(true)
                            .withClickEvent(new ClickEvent(ClickEvent.Action.OPEN_URL, url.toString())))
                            .append("  " + url + "\n远程服请先用 SSH 将本机 " + url.getPort() + " 端口转发至服务器同一端口。"), false)));
                    reply(source, "已登录。CC:C 的请求将使用此 ChatGPT 套餐：https://chatgpt.com/settings/usage");
                } else {
                    var models = accounts.api.models(accounts.access(accounts.requireActive()));
                    if (action.equals("models")) {
                        reply(source, models.stream().map(m -> str(m, "display_name") + " (" + str(m,"slug") + ")").collect(Collectors.joining(", ")));
                    } else if (action.equals("model")) {
                        AgentTurn.select(models, value);
                        host.library.set("model", value);
                        reply(source, "模型：" + value + "，推理强度使用模型默认值。");
                    } else {
                        var current = AgentTurn.select(models, host.library.settings().getProperty("model", "default"));
                        if (!current.has("supported_reasoning_levels"))
                            throw new IOException("该模型没有公布可选推理强度，请使用 default。");
                        var levels = current.getAsJsonArray("supported_reasoning_levels").asList().stream()
                            .map(JsonElement::getAsJsonObject).map(e -> str(e, "effort")).toList();
                        if (!levels.contains(value)) throw new IOException("这个模型支持的推理强度：" + String.join(" / ", levels));
                        host.library.set("effort", value);
                        reply(source, "推理强度：" + value);
                    }
                }
            } catch (Exception e) {
                LOG.warn("CC:C {} failed", action, e);
                reply(source, "CC:C：" + OpenAI.describe(e));
            }
            finally { host.leave(); if (login) host.loginPending.set(false); }
        });
        return say(source, login ? "正在准备 ChatGPT 登录…" : "正在读取账号可用模型…");
    }

    private static void reply(CommandSourceStack source, String text) {
        source.getServer().execute(() -> say(source, text));
    }
}
