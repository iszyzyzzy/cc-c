local prompt = table.concat({...}, " ")
if prompt == "" then
    print(ccagent.trigger() .. "，帮我写一个显示游戏时间的程序")
    return
end
if prompt == "--reset" then
    ccagent.reset()
    print("已开始新对话")
    return
end

local function show(value)
    if type(value) == "table" then return textutils.serialize(value, { compact = true }) end
    return tostring(value)
end

local function execute(source)
    local output, size = {}, 0
    local function capture(s)
        if size < 24000 then output[#output + 1] = s:sub(1, 24000 - size) end
        size = size + #s
    end
    local function log(...)
        local values = {}
        for i = 1, select("#", ...) do values[i] = show(select(i, ...)) end
        capture(table.concat(values, "\t") .. "\n")
    end
    local env = setmetatable({ print = log, printError = log, write = function(s) capture(tostring(s)) end },
        { __index = _ENV })
    local fn, err = load(source, "=cc_lua", "t", env)
    if not fn then return false, err end
    local values = table.pack(pcall(fn))
    if not values[1] and values[2] == "Terminated" then error("Terminated", 0) end
    for i = 2, values.n do log(values[i]) end
    if size > 24000 then output[#output + 1] = "\n[输出已截断]" end
    return values[1], table.concat(output)
end

local context = ("CC #%d，当前目录 /%s%s"):format(os.getComputerID(), shell.dir(), turtle and "，海龟" or "")
local function readPage(path, offset, count)
    local f, err = fs.open(shell.resolve(path), "rb")
    if not f then return false, err end
    local ok, data = pcall(function()
        assert(f.seek("set", offset))
        return f.read(count) or ""
    end)
    f.close()
    return ok, data
end

local id = ccagent.start(context .. "\n" .. prompt)
print("处理中…  Ctrl+T 取消")
local ok, err = pcall(function()
    while true do
        local _, job, kind, text, call, payload, count = os.pullEvent("cc_agent")
        if id == job then
            if kind == "done" then return end
            if kind == "error" then error(text, 0) end
            if kind == "text" then print(text) end
            if kind == "read" then
                print("读取 " .. text)
                ccagent.answer(id, call, readPage(text, payload, count))
            elseif kind == "lua" then
                print(text)
                local ran, success, result = pcall(execute, payload)
                if not ran and success == "Terminated" then error("Terminated", 0) end
                if ran then ccagent.answer(id, call, success, result)
                else ccagent.answer(id, call, false, tostring(success)) end
            end
        end
    end
end)
if not ok then
    ccagent.cancel(id)
    error(err, 0)
end
