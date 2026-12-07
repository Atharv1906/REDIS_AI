package cache;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

final class CommandsTest {
    private Store store;

    @BeforeEach
    void setUp() { store = new Store(); }

    private byte[] call(String... args) {
        List<byte[]> list = Arrays.stream(args).map(String::getBytes).toList();
        return Commands.dispatch(store, list);
    }

    private byte[] callRaw(byte[]... args) {
        return Commands.dispatch(store, Arrays.asList(args));
    }

    @Test
    void commandShapes() {
        assertArrayEquals("+PONG\r\n".getBytes(), call("ping"));
        assertArrayEquals(Resp.bulk("hello".getBytes()), call("PING", "hello"));
        assertArrayEquals(Resp.bulk(new byte[]{(byte) 0xff}),
                callRaw("ECHO".getBytes(), new byte[]{(byte) 0xff}));
        assertArrayEquals(Resp.bulk(null), call("GET", "absent"));
        assertArrayEquals("+OK\r\n".getBytes(), call("SET", "k", "v"));
        assertArrayEquals(Resp.bulk("v".getBytes()), call("GET", "k"));
        assertArrayEquals(":2\r\n".getBytes(), call("EXISTS", "k", "k", "absent"));
        assertArrayEquals(":1\r\n".getBytes(), call("DBSIZE"));
        assertArrayEquals(":1\r\n".getBytes(), call("DEL", "k", "k"));
        assertArrayEquals("+OK\r\n".getBytes(), call("SELECT", "0"));
        for (String field : new String[]{"LIB-NAME", "LIB-VER"}) {
            assertArrayEquals("+OK\r\n".getBytes(), call("CLIENT", "SETINFO", field, "test"));
        }
        assertArrayEquals("+OK\r\n".getBytes(), call("FLUSHDB"));
        assertArrayEquals(":0\r\n".getBytes(), call("DBSIZE"));
    }

    @Test
    void optionsAndExpiry() {
        assertArrayEquals("+OK\r\n".getBytes(), call("SET", "k", "v", "NX", "EX", "300"));
        assertArrayEquals(Resp.bulk(null), call("SET", "k", "new", "NX"));
        assertArrayEquals(Resp.bulk(null), call("SET", "absent", "v", "XX"));
        assertArrayEquals("+OK\r\n".getBytes(), call("SET", "k", "new", "PX", "300000", "XX"));
        assertTrue(new String(call("TTL", "k")).startsWith(":"));
        assertArrayEquals(":1\r\n".getBytes(), call("PERSIST", "k"));
        assertArrayEquals(":-1\r\n".getBytes(), call("TTL", "k"));
        assertArrayEquals(":1\r\n".getBytes(), call("PEXPIRE", "k", "50000"));
        assertTrue(new String(call("PTTL", "k")).startsWith(":"));
        assertArrayEquals(":1\r\n".getBytes(), call("EXPIRE", "k", "-1"));
        assertArrayEquals(":-2\r\n".getBytes(), call("TTL", "k"));
    }

    @Test
    void invalidCommandsDoNotMutate() {
        call("SET", "k", "old");
        String[][] options = {
                {"EX"}, {"EX", "0"}, {"PX", "-1"}, {"NX", "XX"},
                {"NX", "NX"}, {"EX", "1", "PX", "1"}, {"EX", "x"},
                {"EX", "9223372036854775807"}, {"GET"}, {"PX", "1_000"},
        };
        for (String[] opt : options) {
            String[] full = new String[opt.length + 3];
            full[0] = "SET"; full[1] = "k"; full[2] = "new";
            System.arraycopy(opt, 0, full, 3, opt.length);
            assertTrue(new String(call(full)).startsWith("-ERR "), String.join(" ", opt));
            assertArrayEquals("old".getBytes(), store.get(Bytes.ofString("k")));
        }
        String[][] bad = {{}, {"GET"}, {"HELLO", "3"}, {"SELECT", "1"},
                          {"EXPIRE", "k", "9".repeat(100)}, {"PING", "a", "b"}};
        for (String[] args : bad) {
            assertTrue(new String(call(args)).startsWith("-ERR "));
        }
    }
}
