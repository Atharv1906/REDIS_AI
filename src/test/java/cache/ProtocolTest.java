package cache;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import org.junit.jupiter.api.Test;

final class ProtocolTest {
    static byte[] request(byte[]... args) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(("*" + args.length + "\r\n").getBytes());
        for (byte[] a : args) out.write(Resp.bulk(a));
        return out.toByteArray();
    }

    static byte[] s(String s) { return s.getBytes(); }

    private List<byte[]> parse(byte[] wire) throws IOException {
        return Resp.readRequest(new ByteArrayInputStream(wire));
    }

    @Test
    void binaryAndPipeline() throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        buf.write(request(s("ECHO"), new byte[]{0, (byte) 0xff, '\r', '\n'}));
        buf.write(request(s("PING")));
        InputStream in = new ByteArrayInputStream(buf.toByteArray());
        List<byte[]> a = Resp.readRequest(in);
        assertArrayEquals(s("ECHO"), a.get(0));
        assertArrayEquals(new byte[]{0, (byte) 0xff, '\r', '\n'}, a.get(1));
        assertArrayEquals(s("PING"), Resp.readRequest(in).get(0));
    }

    @Test
    void rejectsBadFramesAndLimits() {
        String[] frames = {
                "*0\r\n", "*129\r\n", "PING\r\n", "*-1\r\n",
                "*1\r\n$-1\r\n", "*1\r\n$x\r\n",
                "*1\r\n$1048577\r\n",
        };
        for (String f : frames) {
            assertThrows(Resp.ProtocolException.class, () -> parse(f.getBytes()), "frame: " + f);
        }
        // Oversized header lines
        byte[] longStar = ("*" + "1".repeat(129) + "\r\n").getBytes();
        assertThrows(Resp.ProtocolException.class, () -> parse(longStar));
    }

    @Test
    void badBulkTerminator() {
        assertThrows(Resp.ProtocolException.class, () -> parse("*1\r\n$1\r\naXX".getBytes()));
    }

    @Test
    void requestBudget() throws IOException {
        byte[] big = new byte[Resp.MAX_BULK];
        byte[] body = new byte[4096];
        ByteArrayOutputStream w = new ByteArrayOutputStream();
        w.write("*3\r\n".getBytes());
        w.write(Resp.bulk(big));
        w.write(Resp.bulk(big));
        w.write(Resp.bulk(body));
        Resp.ProtocolException ex = assertThrows(Resp.ProtocolException.class, () -> parse(w.toByteArray()));
        assertTrue(ex.getMessage().contains("request exceeds limit"));
    }

    @Test
    void truncatedFrame() {
        for (String wire : new String[]{"*1\r\n$5\r\nabc", "*1\r\n$5"}) {
            assertThrows(EOFException.class, () -> parse(wire.getBytes()));
        }
    }
}
