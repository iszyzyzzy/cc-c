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

local function execute(source, job, call)
    local output, size, outputId = {}, 0, nil
    local function capture(s)
        output[#output + 1] = s
        size = size + #s
        if size > 24000 or (outputId and size >= 8192) then
            outputId = ccagent.spill(job, call, table.concat(output))
            output, size = {}, 0
        end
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
    if outputId then
        if size > 0 then ccagent.spill(job, call, table.concat(output)) end
        return values[1], "完整输出请用 cc_output 读取，id=" .. outputId
    end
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

local function edit(path, args)
    path = shell.resolve(path)
    local old, replacement = args.old, args.replacement
    assert(type(old) == "string" and old ~= "" and type(replacement) == "string", "请输入非空旧片段和替换文本")
    local f = assert(fs.open(path, "rb"))
    local body = f.readAll() or ""
    f.close()
    local a, b = body:find(old, 1, true)
    assert(a, "未找到旧片段")
    assert(not body:find(old, a + 1, true), "旧片段不唯一")
    local updated = body:sub(1, a - 1) .. replacement .. body:sub(b + 1)
    local free = fs.getFreeSpace(path)
    assert(type(free) ~= "number" or #updated - #body <= free, "磁盘空间不足")
    f = assert(fs.open(path, "wb"))
    f.write(updated)
    f.close()
    return "已替换一处"
end

local function preview(path, args)
    local input = assert(textutils.unserialiseJSON(args.event), "event 须为 JSON 数组")
    local parent = term.current()
    local w, h = parent.getSize()
    local screen = window.create(parent, 1, 1, w, h, false)
    local task = coroutine.create(function() return shell.execute("/" .. shell.resolve(path)) end)
    local timer = os.startTimer(2)
    local event, status, success = {}, "试跑时间到", true
    while true do
        term.redirect(screen)
        local ok, filter = coroutine.resume(task, table.unpack(event))
        term.redirect(parent)
        if not ok or coroutine.status(task) == "dead" then
            success = ok and filter ~= false
            status = success and "程序已退出" or ("程序出错：" .. tostring(filter))
            break
        end
        if input[1] and (not filter or input[1] == filter) then
            event, input = input, {}
        else
            repeat
                event = table.pack(os.pullEvent())
                if event[1] == "timer" and event[2] == timer then break end
            until not filter or filter == event[1]
            if event[1] == "timer" and event[2] == timer then break end
        end
    end
    os.cancelTimer(timer)
    local lines = {}
    for y = 1, h do lines[y] = screen.getLine(y):gsub(" +$", "") end
    local result = status .. "\n" .. table.concat(lines, "\n"):gsub("\n+$", "")
    if not success then error(result, 0) end
    return result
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
            elseif kind == "cc_preview" or kind == "cc_edit" then
                print((kind == "cc_preview" and "试跑 " or "编辑 ") .. text)
                local ran, result = pcall(kind == "cc_preview" and preview or edit, text, textutils.unserialiseJSON(payload))
                if not ran and result == "Terminated" then error(result, 0) end
                ccagent.answer(id, call, ran, tostring(result))
            elseif kind == "lua" then
                print(text)
                local ran, success, result = pcall(execute, payload, id, call)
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
