package ccagent;

import java.io.IOException;
import java.util.HashSet;
import java.util.Set;

final class Service implements AutoCloseable {
    interface Connector { Codex open() throws IOException; }
    final Library library;
    volatile String trigger;
    private final Connector connector;
    private final Set<Codex> connections = new HashSet<>();
    private boolean stopped;

    Service(Library library, Connector connector) throws IOException {
        this.library = library;
        this.connector = connector;
        trigger = library.settings().getProperty("trigger", "@防御龙");
    }

    synchronized Codex connect() throws IOException {
        if (stopped) throw new IOException("服务器正在关闭");
        var rpc = connector.open();
        connections.add(rpc);
        return rpc;
    }

    synchronized void release(Codex rpc) { connections.remove(rpc); }

    @Override public synchronized void close() {
        stopped = true;
        connections.forEach(Codex::abort);
        connections.clear();
    }
}
