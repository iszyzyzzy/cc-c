package ccagent;

import java.io.IOException;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

final class Service implements AutoCloseable {
    final Library library;
    final Accounts accounts;
    final AtomicBoolean loginPending = new AtomicBoolean();
    volatile String trigger;
    private final Set<Thread> workers = new HashSet<>();
    private boolean stopped;

    Service(Library library, Accounts accounts) throws IOException {
        this.library = library;
        this.accounts = accounts;
        trigger = library.settings().getProperty("trigger","@防御龙");
    }

    synchronized void enter() throws IOException {
        if (stopped) throw new IOException("服务器正在关闭");
        workers.add(Thread.currentThread());
    }

    synchronized void leave() { workers.remove(Thread.currentThread()); }

    @Override public synchronized void close() {
        stopped = true;
        workers.forEach(Thread::interrupt);
        accounts.api.http.shutdownNow();
    }
}
