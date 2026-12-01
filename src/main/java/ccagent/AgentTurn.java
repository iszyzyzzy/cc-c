package ccagent;

import com.google.gson.JsonObject;
import java.io.IOException;
import java.util.*;

import static ccagent.Codex.str;

final class AgentTurn {
    record Result(boolean ok, String text) {}
    interface Terminal {
        Result run(String action, String code) throws InterruptedException;
        void message(String text);
    }

    private static Map<String, Object> tool(String name, String description, String... args) {
        var properties = new LinkedHashMap<String, Object>();
        for (String arg : args) properties.put(arg, Map.of("type", "string"));
        return Map.of("type", "function", "name", name, "description", description, "deferLoading", false,
            "inputSchema", Map.of("type", "object", "properties", properties,
            "required", List.of(args), "additionalProperties", false));
    }

    private static final List<?> TOOLS = List.of(
        tool("cc_lua", "在本台 CraftOS 运行一段 Lua，可使用 shell、fs、peripheral 和 turtle。action 是显示给玩家的简短动作；code 的 print 和返回值会送回给你。", "action", "code"),
        tool("cc_skill", "读取共享技能目录中的文本。先读 SKILL.md；file 是技能目录内的相对路径。", "name", "file"),
        tool("cc_remember", "把用户明确要求共享的一条长期事实记入所有电脑的笔记。", "note"));

    static List<JsonObject> models(Codex rpc) throws IOException {
        var rows = new ArrayList<JsonObject>();
        var params = new HashMap<String, Object>();
        do {
            var page = rpc.request("model/list", params);
            page.getAsJsonArray("data").forEach(row -> rows.add(row.getAsJsonObject()));
            params.put("cursor", str(page,"nextCursor"));
        } while (!"".equals(params.get("cursor")));
        return rows;
    }

    static JsonObject select(List<JsonObject> models, String selected) throws IOException {
        return models.stream().filter(m -> "default".equals(selected)
            ? m.get("isDefault").getAsBoolean() : selected.equals(str(m,"model"))).findFirst()
            .orElseThrow(() -> new IOException("账号没有可用的模型 " + selected + "，请用 /ccc models 查看。"));
    }

    static String run(Codex rpc, Library lib, String previous, String prompt, Terminal terminal)
        throws IOException, InterruptedException {
        rpc.requireChatGPT();
        var settings = lib.settings();
        var model = select(models(rpc), settings.getProperty("model", "default"));
        String effort = settings.getProperty("effort", "default");
        if (effort.equals("default")) effort = str(model, "defaultReasoningEffort");
        var params = new HashMap<String, Object>();
        params.put("model", str(model,"model"));
        params.put("modelProvider", "openai");
        params.put("developerInstructions", lib.instructions());
        params.put("approvalPolicy", "never");
        params.put("sandbox", "read-only");
        if (previous == null) {
            params.put("environments", List.of());
            params.put("dynamicTools", TOOLS);
            params.put("allowProviderModelFallback", false);
        } else {
            params.put("threadId", previous);
            params.put("excludeTurns", true);
        }
        var thread = rpc.request(previous == null ? "thread/start" : "thread/resume", params);
        String threadId = str(thread.getAsJsonObject("thread"), "id");
        var started = rpc.request("turn/start", Map.of("threadId", threadId, "effort", effort, "environments", List.of(),
            "input", List.of(Map.of("type", "text", "text", prompt))));
        String turnId = str(started.getAsJsonObject("turn"), "id");
        while (true) {
            var msg = rpc.next();
            var p = msg.getAsJsonObject("params");
            String method = str(msg, "method");
            switch (method) {
                case "item/tool/call" -> {
                    if (!threadId.equals(str(p,"threadId")) || !turnId.equals(str(p,"turnId"))) {
                        rpc.reply(msg.get("id"), false, "任务已结束");
                        continue;
                    }
                    Result result;
                    try {
                        var a = p.getAsJsonObject("arguments");
                        result = switch (str(p,"tool")) {
                            case "cc_lua" -> terminal.run(str(a,"action"), str(a,"code"));
                            case "cc_skill" -> new Result(true, lib.skill(str(a,"name"), str(a,"file")));
                            case "cc_remember" -> new Result(true, lib.remember(str(a,"note")));
                            default -> new Result(false, "没有这个工具");
                        };
                    } catch (IOException | IllegalArgumentException e) {
                        result = new Result(false, e.getMessage());
                    }
                    rpc.reply(msg.get("id"), result.ok, result.text);
                }
                case "item/completed" -> {
                    var item = p.getAsJsonObject("item");
                    if (turnId.equals(str(p,"turnId")) && "agentMessage".equals(str(item,"type")))
                        terminal.message(str(item,"text"));
                }
                case "turn/completed" -> {
                    var turn = p.getAsJsonObject("turn");
                    if (!turnId.equals(str(turn,"id"))) continue;
                    if (!"completed".equals(str(turn,"status"))) {
                        var error = turn.get("error");
                        throw new IOException(error != null && error.isJsonObject()
                            ? str(error.getAsJsonObject(),"message") : "任务已中断");
                    }
                    return threadId;
                }
                default -> rpc.unsupported(msg);
            }
        }
    }
}
