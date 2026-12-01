-- 在 CraftOS 拆分参数前识别呼叫，保留提示词里的空格和引号。
local run = shell.run
shell.run = function(line, ...)
    if type(line) == "string" and select("#", ...) == 0 then
        local trigger = ccagent.trigger()
        if line:sub(1, #trigger) == trigger then
            local rest = line:sub(#trigger + 1)
            local prompt = rest:match("^，%s*(.*)") or rest:match("^,%s*(.*)") or rest:match("^%s+(.*)")
            if rest == "" or prompt then
                return shell.execute("/rom/programs/agent.lua", prompt or "")
            end
        end
    end
    return run(line, ...)
end
