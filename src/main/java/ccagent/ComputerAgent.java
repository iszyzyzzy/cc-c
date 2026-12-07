package ccagent;

import dan200.computercraft.api.lua.*;
import java.io.IOException;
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

    ComputerAgent(Service service, int computerId, Events events) {
        this.service = service;
        this.events = events;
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

    @LuaFunction public synchronized void cancel(int job) {
        if (active != null && active.id == job) stop();
    }

    @LuaFunction public synchronized void reset() throws LuaException {
        if (active != null) throw new LuaException("CC:C is busy");
        try { conversation.reset(); }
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

        private AgentTurn.Result request(String kind, String action, Object payload, Long offset) throws InterruptedException {
            var reply = new CompletableFuture<AgentTurn.Result>();
            synchronized (ComputerAgent.this) {
                if (active != this) throw new InterruptedException();
                result = reply;
                pageOffset = offset;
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
