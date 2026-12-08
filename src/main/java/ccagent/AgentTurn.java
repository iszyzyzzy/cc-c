package ccagent;

import com.google.gson.*;
import java.io.IOException;
import java.util.*;
import static ccagent.OpenAI.*;

final class AgentTurn {
    static int compactTokens(JsonObject model, String setting) {
        long window = model.has("context_window") ? model.get("context_window").getAsLong() : 0;
        long target = "auto".equals(setting) ? (window > 0 ? 258_000 : 196_608) : Integer.parseInt(setting);
        return (int)(window > 0 ? Math.min(target, window * 4 / 5) : target);
    }
    record Result(boolean ok, String text, Long next_offset) {
        Result(boolean ok, String text) { this(ok, text, null); }
    }
    record Conversation(String client, JsonArray history) {}
    interface Terminal {
        Result run(String action, String code) throws InterruptedException;
        Result read(String path, long offset) throws InterruptedException;
        Result command(String kind, JsonObject args) throws InterruptedException, IOException;
        Result output(String id, long offset) throws IOException;
        void checkpoint(Conversation state) throws IOException, InterruptedException;
        void message(String text);
    }

    private static Map<String, Object> tool(String name, String description, String... args) {
        var properties = new LinkedHashMap<String, Object>();
        for (String arg : args) properties.put(arg, arg.equals("offset") ? Map.of("type","integer","minimum",0) : Map.of("type","string"));
        return Map.of("type","function","name",name,"description",description,"strict",true,
            "parameters",Map.of("type","object","properties",properties,"required",List.of(args),"additionalProperties",false));
    }

    private static final JsonElement TOOLS = JSON.toJsonTree(List.of(Map.of("type","namespace","name","craftos",
        "description","当前 ComputerCraft 电脑及服务器共享资料", "tools", List.of(
        tool("cc_lua","在本台 CraftOS 运行 Lua，action 是给玩家看的动作；print 和返回值会送回给你。","action","code"),
        tool("cc_read","分页读取本机文本文件，path 相对 shell 当前目录。offset 是字节位置，从 0 开始；有 next_offset 就可从该位置继续，没有即已到末尾。","path","offset"),
        tool("cc_skill","分页读取共享技能，先读 SKILL.md。offset 从 0 开始，用返回的 next_offset 继续，没有即已到末尾。","name","file","offset"),
        tool("cc_output","分页读 cc_lua 返回的长输出编号，从字节位置 0 或 next_offset 续读，无需重跑。","id","offset"),
        tool("cc_edit","精确替换唯一匹配的 old 文本，缺失或不唯一则不改。","path","old","replacement"),
        tool("cc_preview","隐藏终端试跑脚本最多两秒，返回屏幕文字。event 为 JSON 事件数组，如 [] 或 [\"mouse_click\",1,4,2]。外设操作仍会生效。","path","event"),
        tool("cc_remember","把玩家明确要求共享的一条长期事实记入所有电脑的笔记。","note")))));

    static JsonObject select(List<JsonObject> models, String selected) throws IOException {
        return models.stream().filter(m -> selected.equals("default") || selected.equals(str(m,"slug"))).findFirst()
            .orElseThrow(() -> new IOException("账号没有可用的模型 " + selected + "，请用 /ccc models 查看。"));
    }

    static Conversation run(Accounts accounts, Library lib, Conversation previous, String prompt, Terminal terminal)
        throws IOException, InterruptedException {
        String client = accounts.requireActive();
        var settings = lib.settings();
        var api = accounts.api;
        var model = select(api.models(accounts.access(client)), settings.getProperty("model","default"));
        var input = new JsonArray();
        if (previous != null && previous.client.equals(client)) input.addAll(previous.history);
        input.add(JSON.toJsonTree(Map.of("role","user","content",prompt)));
        var body = new JsonObject();
        body.addProperty("model", required(model,"slug"));
        body.addProperty("instructions", lib.instructions());
        body.addProperty("store", false);
        body.addProperty("stream", true);
        body.add("include", JSON.toJsonTree(List.of("reasoning.encrypted_content")));
        body.add("tools", TOOLS);
        body.add("context_management", JSON.toJsonTree(List.of(Map.of("type","compaction","compact_threshold",compactTokens(model,settings.getProperty("context","auto"))))));
        String effort = settings.getProperty("effort","default");
        if (!"default".equals(effort)) body.add("reasoning", JSON.toJsonTree(Map.of("effort",effort)));
        while (true) {
            body.add("input", input);
            var output = api.respond(accounts.access(client), body);
            if (output.asList().stream().anyMatch(e -> "compaction".equals(str(e.getAsJsonObject(),"type")))) {
                // 检查点已包含上一请求的历史。本次输出整批保留，工具回执仍能对应原调用。
                input = new JsonArray();
                terminal.message("较早的上下文已压缩。");
            }
            input.addAll(output);
            // 即使中途关机，恢复时也必须给整批调用配齐回执。
            var slots = new HashMap<String,Integer>();
            for (var el : output) {
                var item = el.getAsJsonObject();
                if (!"function_call".equals(str(item,"type"))) continue;
                var call = required(item,"call_id");
                slots.put(call,input.size());
                input.add(receipt(call,new Result(false,"尚未派发。")));
            }
            boolean called = false;
            for (var el : output) {
                var item = el.getAsJsonObject();
                switch (str(item,"type")) {
                    case "message" -> {
                        for (var part : item.getAsJsonArray("content")) {
                            var content = part.getAsJsonObject();
                            String text = str(content, "refusal".equals(str(content,"type")) ? "refusal" : "text");
                            if (!text.isEmpty()) terminal.message(text);
                        }
                    }
                    case "function_call" -> {
                        if (Thread.interrupted()) throw new InterruptedException();
                        called = true;
                        String call = required(item,"call_id");
                        var name = str(item,"name");
                        boolean action = Set.of("cc_lua","cc_edit","cc_preview","cc_remember").contains(name);
                        int slot = slots.get(call);
                        if (action) {
                            input.set(slot,receipt(call,new Result(false,"准备执行，但未确认结果。先检查实际状态，不要直接重做。")));
                            terminal.checkpoint(new Conversation(client,input));
                        }
                        Result result;
                        try {
                            var args = JsonParser.parseString(required(item,"arguments")).getAsJsonObject();
                            result = switch (name) {
                                case "cc_output" -> terminal.output(required(args,"id"), TextPage.offset(args));
                                case "cc_edit","cc_preview" -> terminal.command(name,args);
                                case "cc_lua" -> terminal.run(required(args,"action"), required(args,"code"));
                                case "cc_read" -> terminal.read(required(args,"path"), TextPage.offset(args));
                                case "cc_skill" -> lib.skill(required(args,"name"), required(args,"file"), TextPage.offset(args));
                                case "cc_remember" -> new Result(true, lib.remember(required(args,"note")));
                                default -> new Result(false, "没有这个工具");
                            };
                        } catch (IOException | JsonParseException | IllegalArgumentException | IllegalStateException e) {
                            result = new Result(false, e.getMessage());
                        }
                        input.set(slot,receipt(call,result));
                        if (action) terminal.checkpoint(new Conversation(client,input));
                    }
                }
            }
            if (!called) return new Conversation(client, input);
        }
    }
    private static JsonElement receipt(String call, Result result) {
        return JSON.toJsonTree(Map.of("type","function_call_output","call_id",call,"output",JSON.toJson(result)));
    }
}
