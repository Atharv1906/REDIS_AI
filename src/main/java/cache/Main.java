package cache;

import java.util.logging.Level;
import java.util.logging.Logger;

/** Educational RESP2 cache server. Not a production Redis replacement. */
public final class Main {
    private static final Logger LOG = Logger.getLogger(Main.class.getName());

    public static void main(String[] args) throws Exception {
        String host = "127.0.0.1";
        int port = 6379;
        long maxBytes = 16L * 1024 * 1024;
        int maxClients = 100;
        int timeoutMs = 30_000;

        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--host" -> host = args[++i];
                case "--port" -> port = Integer.parseInt(args[++i]);
                case "--max-bytes" -> maxBytes = Long.parseLong(args[++i]);
                case "--max-clients" -> maxClients = Integer.parseInt(args[++i]);
                case "--timeout" -> timeoutMs = (int) (Double.parseDouble(args[++i]) * 1000);
                default -> {
                    System.err.println("unknown argument: " + args[i]);
                    System.exit(2);
                }
            }
        }
        if (port < 0 || port > 65535) {
            System.err.println("port must be between 0 and 65535");
            System.exit(2);
        }
        if (maxBytes <= 0 || maxClients <= 0 || timeoutMs <= 0) {
            System.err.println("limits and timeout must be positive and finite");
            System.exit(2);
        }

        CacheServer server = new CacheServer(new Store(maxBytes), maxClients, timeoutMs);
        int actualPort = server.start(host, port);
        LOG.log(Level.INFO, "Listening on {0}:{1} (volatile, unauthenticated RESP2)",
                new Object[]{host, actualPort});
        Runtime.getRuntime().addShutdownHook(new Thread(server::close));
        Thread.currentThread().join();
    }
}
