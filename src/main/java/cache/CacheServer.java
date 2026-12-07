package cache;

import java.io.BufferedInputStream;
import java.io.EOFException;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.logging.Level;
import java.util.logging.Logger;

/** Blocking-IO server: one virtual thread per connection, a shared Store guarded by a lock. */
public final class CacheServer {
    private static final Logger LOG = Logger.getLogger(CacheServer.class.getName());

    private final Store store;
    private final int maxClients;
    private final int timeoutMs;
    private final ReentrantLock storeLock = new ReentrantLock();
    private final Set<Socket> connections = Collections.synchronizedSet(new HashSet<>());
    private final java.util.concurrent.atomic.AtomicInteger clientCount = new java.util.concurrent.atomic.AtomicInteger();

    private ServerSocket listener;
    private Thread acceptor;
    private ScheduledExecutorService janitor;
    private final java.util.concurrent.ExecutorService workers =
            Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("cache-client-", 0).factory());
    private final ScheduledThreadPoolExecutor writeTimeouts = createWriteTimeouts();
    private volatile boolean closing = false;

    private static ScheduledThreadPoolExecutor createWriteTimeouts() {
        ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1, r -> {
            Thread t = new Thread(r, "cache-write-timeouts");
            t.setDaemon(true);
            return t;
        });
        executor.setRemoveOnCancelPolicy(true);
        return executor;
    }

    public CacheServer() { this(new Store(), 100, 30_000); }

    public CacheServer(Store store, int maxClients, int timeoutMs) {
        if (maxClients <= 0 || timeoutMs <= 0) {
            throw new IllegalArgumentException("client limit and timeout must be positive");
        }
        this.store = store;
        this.maxClients = maxClients;
        this.timeoutMs = timeoutMs;
    }

    public Store store() { return store; }
    public int connectionCount() { return connections.size(); }

    public int start(String host, int port) throws IOException {
        listener = new ServerSocket();
        listener.setReuseAddress(true);
        listener.bind(new InetSocketAddress(host, port));
        int actualPort = listener.getLocalPort();
        acceptor = Thread.ofPlatform().name("cache-acceptor").start(this::acceptLoop);
        janitor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "cache-janitor");
            t.setDaemon(true);
            return t;
        });
        janitor.scheduleAtFixedRate(this::sweepTick, 1, 1, TimeUnit.SECONDS);
        return actualPort;
    }

    private void sweepTick() {
        if (closing) return;
        storeLock.lock();
        try { store.sweep(128); } finally { storeLock.unlock(); }
    }

    private void acceptLoop() {
        while (!closing) {
            Socket socket;
            try {
                socket = listener.accept();
            } catch (IOException e) {
                if (!closing) LOG.log(Level.FINE, "accept failed", e);
                return;
            }
            if (closing) {
                closeQuietly(socket);
                return;
            }
            synchronized (connections) {
                if (closing) {
                    closeQuietly(socket);
                    return;
                }
                boolean admitted = clientCount.get() < maxClients;
                if (admitted) clientCount.incrementAndGet();
                connections.add(socket);
                workers.submit(() -> handle(socket, admitted));
            }
        }
    }

    private void handle(Socket socket, boolean admitted) {
        try {
            OutputStream out = socket.getOutputStream();
            if (!admitted) {
                writeReply(socket, out, Resp.error("maximum clients reached"));
                return;
            }
            InputStream in = new BufferedInputStream(socket.getInputStream());
            while (true) {
                List<byte[]> args;
                try {
                    args = Resp.readRequest(new RequestInputStream(in, socket, timeoutMs));
                } catch (EOFException e) {
                    return;
                } catch (InterruptedIOException e) {
                    writeReply(socket, out, Resp.error("request timed out"));
                    return;
                } catch (Resp.ProtocolException e) {
                    writeReply(socket, out, Resp.error(e.getMessage()));
                    return;
                }
                byte[] reply;
                storeLock.lock();
                try { reply = Commands.dispatch(store, args); } finally { storeLock.unlock(); }
                writeReply(socket, out, reply);
            }
        } catch (IOException e) {
            LOG.log(Level.FINE, "client disconnected or write failed", e);
        } finally {
            if (admitted) clientCount.decrementAndGet();
            connections.remove(socket);
            closeQuietly(socket);
        }
    }

    private static final class RequestInputStream extends FilterInputStream {
        private final Socket socket;
        private final long deadline;

        private RequestInputStream(InputStream in, Socket socket, int timeoutMs) {
            super(in);
            this.socket = socket;
            this.deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        }

        private void updateTimeout() throws IOException {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) throw new InterruptedIOException("request timed out");
            socket.setSoTimeout((int) Math.min(Integer.MAX_VALUE,
                    (remaining + 999_999L) / 1_000_000L));
        }

        @Override
        public int read() throws IOException {
            updateTimeout();
            int result = in.read();
            updateTimeout();
            return result;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            updateTimeout();
            int result = in.read(b, off, len);
            updateTimeout();
            return result;
        }
    }

    private void writeReply(Socket socket, OutputStream out, byte[] reply) throws IOException {
        Object guard = new Object();
        boolean[] finished = {false};
        ScheduledFuture<?> timeout;
        try {
            timeout = writeTimeouts.schedule(() -> {
                synchronized (guard) {
                    if (!finished[0]) closeQuietly(socket);
                }
            }, timeoutMs, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException e) {
            throw new IOException("cannot schedule reply timeout", e);
        }
        try {
            out.write(reply);
            out.flush();
        } finally {
            synchronized (guard) {
                finished[0] = true;
                timeout.cancel(false);
            }
        }
    }

    public synchronized void close() {
        closing = true;
        if (listener != null) closeQuietly(listener);
        if (janitor != null) janitor.shutdownNow();
        synchronized (connections) {
            workers.shutdown();
            for (Socket s : connections) closeQuietly(s);
        }
        try {
            if (!workers.awaitTermination(5, TimeUnit.SECONDS)) workers.shutdownNow();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        writeTimeouts.shutdown();
        if (acceptor != null) {
            try { acceptor.join(2000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
    }

    private static void closeQuietly(AutoCloseable c) {
        try { c.close(); } catch (Exception ignored) {}
    }
}
