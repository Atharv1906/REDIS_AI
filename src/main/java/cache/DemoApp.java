package cache;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.core.type.TypeReference;
import java.util.LinkedHashMap;
import java.util.Map;
import redis.clients.jedis.DefaultJedisClientConfig;
import redis.clients.jedis.HostAndPort;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.RedisProtocol;
import redis.clients.jedis.params.SetParams;

/** Demonstration cache-aside app. Replace getProductFromDatabase with a real query. */
public final class DemoApp {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static Jedis cache;

    static Jedis defaultCache() {
        String host = System.getenv().getOrDefault("REDIS_HOST", "localhost");
        int port = Integer.parseInt(System.getenv().getOrDefault("REDIS_PORT", "6379"));
        return new Jedis(new HostAndPort(host, port),
                DefaultJedisClientConfig.builder()
                        .protocol(RedisProtocol.RESP2)
                        .connectionTimeoutMillis(5000)
                        .socketTimeoutMillis(5000)
                        .build());
    }

    public static void setCache(Jedis replacement) { cache = replacement; }

    public static Map<String, Object> getProductFromDatabase(int productId) {
        Map<String, Object> product = new LinkedHashMap<>();
        product.put("id", productId);
        product.put("name", "Laptop");
        product.put("price", 65000);
        return product;
    }

    public static Map<String, Object> getProduct(int productId) {
        String key = "product:" + productId;
        if (cache == null) cache = defaultCache();
        try {
            String cached = cache.get(key);
            if (cached != null) {
                System.out.println("Cache hit");
                return JSON.readValue(cached, new TypeReference<LinkedHashMap<String, Object>>() {});
            }
            System.out.println("Cache miss");
            Map<String, Object> product = getProductFromDatabase(productId);
            cache.set(key, JSON.writeValueAsString(product), SetParams.setParams().ex(300));
            return product;
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    public static void main(String[] args) {
        System.out.println(getProduct(101));
        System.out.println(getProduct(101));
        System.out.println(getProduct(102));
        System.out.println(getProduct(102));
        if (cache != null) cache.close();
    }
}
