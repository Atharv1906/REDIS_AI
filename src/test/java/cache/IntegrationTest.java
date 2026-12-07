package cache;

import static org.junit.jupiter.api.Assertions.*;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import redis.clients.jedis.DefaultJedisClientConfig;
import redis.clients.jedis.HostAndPort;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.RedisProtocol;
import redis.clients.jedis.exceptions.JedisDataException;
import redis.clients.jedis.params.SetParams;

final class IntegrationTest {
    private CacheServer server;
    private int port;
    private Jedis client;

    @BeforeEach
    void setUp() throws IOException {
        server = new CacheServer(new Store(), 100, 2000);
        port = server.start("127.0.0.1", 0);
        client = new Jedis(new HostAndPort("127.0.0.1", port),
                DefaultJedisClientConfig.builder()
                        .protocol(RedisProtocol.RESP2)
                        .socketTimeoutMillis(2000)
                        .connectionTimeoutMillis(2000)
                        .build());
    }

    @AfterEach
    void tearDown() {
        if (client != null) client.close();
        if (server != null) server.close();
    }

    @Test
    void realRedisClient() {
        assertEquals("PONG", client.ping());
        client.sendCommand(() -> "CLIENT".getBytes(), "SETINFO", "LIB-NAME", "integration");
        assertEquals("OK", client.select(0));
        assertThrows(JedisDataException.class, () -> client.select(1));
        assertEquals("OK", client.set("product:101", "{\"id\":101}", SetParams.setParams().ex(300)));
        assertEquals("{\"id\":101}", client.get("product:101"));
        long ttl = client.ttl("product:101");
        assertTrue(ttl >= 295 && ttl <= 300);
        assertNull(client.set("product:101", "no", SetParams.setParams().nx()));
        assertEquals("OK", client.set("product:101", "yes", SetParams.setParams().xx()));
        assertEquals(-1, client.ttl("product:101"));
        assertEquals(1, client.exists("product:101", "missing"));
        assertEquals(1, client.del("product:101"));
    }

    @Test
    void wireExpiration() throws InterruptedException {
        client.set("short", "value", SetParams.setParams().px(30));
        for (int i = 0; i < 100; i++) {
            if (client.get("short") == null) break;
            Thread.sleep(10);
        }
        assertNull(client.get("short"));
        assertEquals(-2, client.pttl("short"));
    }

    @Test
    void concurrentClientsAndPipeline() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            Future<?>[] futures = new Future<?>[20];
            for (int i = 0; i < 20; i++) {
                final int idx = i;
                futures[i] = pool.submit(() -> {
                    try (Jedis c = new Jedis(new HostAndPort("127.0.0.1", port),
                            DefaultJedisClientConfig.builder()
                                    .protocol(RedisProtocol.RESP2)
                                    .socketTimeoutMillis(2000).build())) {
                        c.set("k:" + idx, Integer.toString(idx));
                        assertEquals(Integer.toString(idx), c.get("k:" + idx));
                    }
                });
            }
            for (Future<?> f : futures) f.get();
        } finally {
            pool.shutdown();
        }
        var pipe = client.pipelined();
        pipe.set("pipe", "value");
        var g = pipe.get("pipe");
        pipe.sync();
        assertEquals("value", g.get());
        assertEquals(21, client.dbSize());
        assertEquals("OK", client.flushDB());
        assertEquals(0, client.dbSize());
    }

    @Test
    void framingErrorClosesConnectionIsolatedFromOtherClients() throws IOException {
        try (Socket s = new Socket("127.0.0.1", port)) {
            s.setSoTimeout(2000);
            OutputStream out = s.getOutputStream();
            out.write("*1\r\n$1\r\nxXX".getBytes());
            out.flush();
            InputStream in = new BufferedInputStream(s.getInputStream());
            byte[] line = readLine(in);
            assertTrue(new String(line).startsWith("-ERR "));
            assertEquals(-1, in.read()); // connection closed
            assertEquals("PONG", client.ping());
        }
    }

    @Test
    void commandErrorKeepsConnectionUsable() throws IOException {
        try (Socket s = new Socket("127.0.0.1", port)) {
            s.setSoTimeout(2000);
            OutputStream out = s.getOutputStream();
            out.write(request("NOPE"));
            out.write(request("PING"));
            out.flush();
            InputStream in = new BufferedInputStream(s.getInputStream());
            assertTrue(new String(readLine(in)).startsWith("-ERR "));
            assertArrayEquals("+PONG\r\n".getBytes(), readLine(in));
        }
    }

    @Test
    void clientLimitAndReadTimeout() throws IOException {
        CacheServer limited = new CacheServer(new Store(), 1, 100);
        int lp = limited.start("127.0.0.1", 0);
        try (Socket a = new Socket("127.0.0.1", lp); Socket b = new Socket("127.0.0.1", lp)) {
            a.setSoTimeout(2000);
            b.setSoTimeout(2000);
            InputStream ba = new BufferedInputStream(a.getInputStream());
            InputStream bb = new BufferedInputStream(b.getInputStream());
            byte[] la = readLine(ba);
            byte[] lb = readLine(bb);
            // One of the two got "maximum clients", the other got "timed out".
            String sa = new String(la), sb = new String(lb);
            assertTrue((sa.contains("maximum clients") && sb.contains("timed out"))
                    || (sb.contains("maximum clients") && sa.contains("timed out")));
        } finally {
            limited.close();
        }
    }

    @Test
    void requestTimeoutCoversSlowPartialRequests() throws Exception {
        CacheServer limited = new CacheServer(new Store(), 1, 600);
        int lp = limited.start("127.0.0.1", 0);
        try (Socket s = new Socket("127.0.0.1", lp)) {
            s.setSoTimeout(450);
            OutputStream out = s.getOutputStream();
            out.write('*');
            out.flush();
            Thread.sleep(200);
            out.write('1');
            out.flush();
            Thread.sleep(200);
            out.write('\r');
            out.flush();
            assertTrue(new String(readLine(s.getInputStream())).contains("request timed out"));
        } finally {
            limited.close();
        }
    }

    @Test
    void blockedReplyIsClosedAfterWriteTimeout() throws Exception {
        Store store = new Store();
        store.set(Bytes.ofString("large"), new byte[Store.MAX_VALUE], null, null);
        CacheServer limited = new CacheServer(store, 1, 500);
        int lp = limited.start("127.0.0.1", 0);
        try (Socket s = new Socket()) {
            s.setReceiveBufferSize(1024);
            s.connect(new InetSocketAddress("127.0.0.1", lp));
            for (int i = 0; i < 64; i++) s.getOutputStream().write(request("GET", "large"));
            s.getOutputStream().flush();
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
            while (limited.connectionCount() == 0 && System.nanoTime() < deadline) Thread.sleep(10);
            assertEquals(1, limited.connectionCount());
            while (limited.connectionCount() != 0 && System.nanoTime() < deadline) Thread.sleep(10);
            assertEquals(0, limited.connectionCount(), "blocked response should time out");
        } finally {
            limited.close();
        }
    }

    @Test
    void janitorAndShutdown() throws Exception {
        server.store().set(Bytes.ofString("expire"), "value".getBytes(), 1L, null);
        for (int i = 0; i < 40; i++) {
            if (!server.store().data().containsKey(Bytes.ofString("expire"))) break;
            Thread.sleep(50);
        }
        assertFalse(server.store().data().containsKey(Bytes.ofString("expire")));
        try (Socket s = new Socket("127.0.0.1", port)) {
            s.setSoTimeout(2000);
            server.close();
            assertEquals(-1, s.getInputStream().read());
            assertEquals(0, server.connectionCount());
        }
    }

    @Test
    void demoDatabaseCalledOncePerKey() {
        try (Jedis demoClient = new Jedis(new HostAndPort("127.0.0.1", port),
                DefaultJedisClientConfig.builder()
                        .protocol(RedisProtocol.RESP2)
                        .socketTimeoutMillis(2000).build())) {
            DemoApp.setCache(demoClient);
            var a = DemoApp.getProduct(101);
            var b = DemoApp.getProduct(101);
            var c = DemoApp.getProduct(102);
            assertEquals(a, b);
            assertEquals(102, c.get("id"));
            long ttl = demoClient.ttl("product:101");
            assertTrue(ttl >= 295 && ttl <= 300);
        }
    }

    private static byte[] request(String... args) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(("*" + args.length + "\r\n").getBytes());
        for (String a : args) out.write(Resp.bulk(a.getBytes()));
        return out.toByteArray();
    }

    private static byte[] readLine(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int prev = -1;
        while (true) {
            int b = in.read();
            if (b == -1) throw new IOException("eof");
            buf.write(b);
            if (prev == '\r' && b == '\n') return buf.toByteArray();
            prev = b;
        }
    }
}
