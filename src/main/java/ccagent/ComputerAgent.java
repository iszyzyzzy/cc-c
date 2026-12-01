package ccagent;

import dan200.computercraft.api.lua.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;

public final class ComputerAgent implements ILuaAPI {
    interface Events { void send(String event, Object... args); }
    private final Service service;
    private final Events events;
    private Job active;
    private int sequence;
    private String conversation;

    ComputerAgent(Service service, Events events) {
        this.service = service;
        this.events = events;
    }

    @Override public String[] getNames() { return new String[]{"ccagent"}; }

    @LuaFunction public byte[] trigger() { return bytes(service.trigger); }

    @LuaFunction public synchronized int start(IArguments args) throws LuaException {
        if (active != null) throw new LuaException("CC:C is busy");
        String prompt = StandardCharsets.UTF_8.decode(args.getBytes(0)).toString();
        var job = new Job(++sequence, conversation, prompt);
        active = job;
        job.worker.start();
        return job.id;
    }

    @LuaFunction public synchronized void answer(IArguments args) throws LuaException {
        if (active != null && active.id == args.getInt(0) && active.call == args.getInt(1) && active.result != null)
            active.result.complete(new AgentTurn.Result(args.getBoolean(2), StandardCharsets.UTF_8.decode(args.getBytes(3)).toString()));
    }

    @LuaFunction public synchronized void cancel(int job) {
        if (active != null && active.id == job) stop();
    }

    @LuaFunction public synchronized void reset() throws LuaException {
        if (active != null) throw new LuaException("CC:C is busy");
        conversation = null;
    }

    @Override public synchronized void shutdown() {
        stop();
        conversation = null;
    }

    private void stop() {
        if (active == null) return;
        var job = active;
        active = null;
        job.worker.interrupt();
        if (job.rpc != null) job.rpc.abort();
    }

    private static byte[] bytes(String text) { return text.getBytes(StandardCharsets.UTF_8); }

    private final class Job implements AgentTurn.Terminal, Runnable {
        final int id;
        final String previous, prompt;
        final Thread worker;
        Codex rpc;
        int call;
        CompletableFuture<AgentTurn.Result> result;

        Job(int id, String previous, String prompt) {
            this.id = id;
            this.previous = previous;
            this.prompt = prompt;
            worker = Thread.ofVirtual().name("cc-c-turn").unstarted(this);
        }

        @Override public void run() {
            String next = null, failure = null;
            try {
                var connection = service.connect();
                try (connection) {
                    synchronized (ComputerAgent.this) {
                        if (active != this) return;
                        rpc = connection;
                    }
                    rpc.initialize();
                    next = AgentTurn.run(rpc, service.library, previous, prompt, this);
                } finally { service.release(connection); }
            } catch (Exception e) {
                failure = e.getMessage() == null ? e.toString() : e.getMessage();
            } finally {
                synchronized (ComputerAgent.this) {
                    if (active == this) {
                        active = null;
                        if (next != null) conversation = next;
                        events.send("cc_agent", id, failure == null ? "done" : "error", bytes(failure == null ? "" : failure));
                    }
                }
            }
        }

        @Override public AgentTurn.Result run(String action, String code) throws InterruptedException {
            var reply = new CompletableFuture<AgentTurn.Result>();
            synchronized (ComputerAgent.this) {
                if (active != this) throw new InterruptedException();
                result = reply;
                events.send("cc_agent", id, "lua", bytes(action), ++call, bytes(code));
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
