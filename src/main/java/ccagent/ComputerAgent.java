package ccagent;

import dan200.computercraft.api.lua.*;
import java.io.IOException;
import java.nio.file.*;
import java.nio.channels.FileChannel;
import java.nio.ByteBuffer;
import java.util.UUID;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;

public final class ComputerAgent implements ILuaAPI {
    interface Events { void send(String event, Object... args); }
    private final Service service;
    private final Events events;
    private Job active;
    private int sequence;
    private final ConversationFile conversation;
    private final Path outputs;

    ComputerAgent(Service service, int computerId, Events events) {
        this.service = service;
        this.events = events;
        outputs = service.conversations.resolve(computerId + "-outputs");
        conversation = new ConversationFile(service.conversations.resolve(computerId + ".json"));
    }

    @Override public String[] getNames() { return new String[]{"ccagent"}; }

    @LuaFunction public byte[] trigger() { return bytes(service.trigger); }

    @LuaFunction public synchronized int start(IArguments args) throws LuaException {
        if (active != null) throw new LuaException("CC:C is busy");
        String prompt = StandardCharsets.UTF_8.decode(args.getBytes(0)).toString();
        var job = new Job(++sequence, prompt);
        active = job;
        job.worker.start();
        return job.id;
    }

    @LuaFunction public synchronized void answer(IArguments args) throws LuaException {
        if (active != null && active.id == args.getInt(0) && active.call == args.getInt(1) && active.result != null) {
            boolean ok = args.getBoolean(2);
            var data = args.getBytes(3);
            active.result.complete(ok && active.pageOffset != null ? TextPage.decode(active.pageOffset, data)
                : new AgentTurn.Result(ok, StandardCharsets.UTF_8.decode(data).toString()));
        }
    }

    @LuaFunction public synchronized String spill(IArguments args) throws LuaException {
        if (active == null || active.id != args.getInt(0) || active.call != args.getInt(1))
            throw new LuaException("工具调用已结束");
        try {
            if (active.outputId == null) {
                Files.createDirectories(outputs);
                active.outputId = UUID.randomUUID().toString();
            }
            try (var f = FileChannel.open(outputs.resolve(active.outputId), StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
                var chunk = args.getBytes(2);
                while (chunk.hasRemaining()) f.write(chunk);
            }
            return active.outputId;
        } catch (IOException e) { throw new LuaException("暂存输出失败：" + e.getMessage()); }
    }

    @LuaFunction public synchronized void cancel(int job) {
        if (active != null && active.id == job) stop();
    }

    @LuaFunction public synchronized void reset() throws LuaException {
        if (active != null) throw new LuaException("CC:C is busy");
        try {
            conversation.reset();
            if (Files.isDirectory(outputs)) {
                try (var files = Files.list(outputs)) { for (var file : files.toList()) Files.delete(file); }
                Files.delete(outputs);
            }
        }
        catch (IOException e) { throw new LuaException("清除对话失败：" + OpenAI.describe(e)); }
    }

    @Override public synchronized void shutdown() {
        stop();
    }

    private void stop() {
        if (active == null) return;
        var job = active;
        active = null;
        job.worker.interrupt();
    }

    private static byte[] bytes(String text) { return text.getBytes(StandardCharsets.UTF_8); }

    private final class Job implements AgentTurn.Terminal, Runnable {
        final int id;
        final String prompt;
        final Thread worker;
        int call;
        Long pageOffset;
        String outputId;
        CompletableFuture<AgentTurn.Result> result;

        Job(int id, String prompt) {
            this.id = id;
            this.prompt = prompt;
            worker = Thread.ofVirtual().name("cc-c-turn").unstarted(this);
        }

        @Override public void run() {
            String failure = null;
            try {
                service.enter();
                var next = AgentTurn.run(service.accounts, service.library, conversation.read(), prompt, this);
                synchronized (ComputerAgent.this) {
                    if (active == this) conversation.save(next);
                }
            } catch (Exception e) {
                failure = OpenAI.describe(e);
            } finally {
                service.leave();
                synchronized (ComputerAgent.this) {
                    if (active == this) {
                        active = null;
                        events.send("cc_agent", id, failure == null ? "done" : "error", bytes(failure == null ? "" : failure));
                    }
                }
            }
        }

        @Override public AgentTurn.Result run(String action, String code) throws InterruptedException {
            return request("lua", action, bytes(code), null);
        }

        @Override public AgentTurn.Result read(String path, long offset) throws InterruptedException {
            return request("read", path, offset, offset);
        }

        @Override public void checkpoint(AgentTurn.Conversation state) throws IOException, InterruptedException {
            synchronized (ComputerAgent.this) {
                if (active != this) throw new InterruptedException();
                conversation.save(state);
            }
        }

        @Override public AgentTurn.Result command(String kind, com.google.gson.JsonObject args) throws InterruptedException, IOException {
            return request(kind, OpenAI.required(args,"path"), bytes(OpenAI.JSON.toJson(args)), null);
        }

        @Override public AgentTurn.Result output(String id, long offset) throws IOException {
            try (var in = FileChannel.open(outputs.resolve(UUID.fromString(id).toString()))) {
                in.position(offset);
                var page = ByteBuffer.allocate(TextPage.SIZE + 1);
                while (page.hasRemaining() && in.read(page) != -1) {}
                return TextPage.decode(offset,page.flip());
            }
        }

        private AgentTurn.Result request(String kind, String action, Object payload, Long offset) throws InterruptedException {
            var reply = new CompletableFuture<AgentTurn.Result>();
            synchronized (ComputerAgent.this) {
                if (active != this) throw new InterruptedException();
                result = reply;
                pageOffset = offset;
                outputId = null;
                events.send("cc_agent", id, kind, bytes(action), ++call, payload, TextPage.SIZE + 1);
            }
            try { return reply.get(); }
            catch (ExecutionException e) { throw new IllegalStateException(e.getCause()); }
        }

        @Override public void message(String text) {
            synchronized (ComputerAgent.this) {
                if (active == this) events.send("cc_agent", id, "text", bytes(text));
            }
        }
    }
}
