package cache;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** Bounded RESP2 array-of-bulk-strings codec. */
public final class Resp {
    public static final int MAX_ARGS = 128;
    public static final int MAX_BULK = 1024 * 1024;
    public static final int MAX_REQUEST = 2 * MAX_BULK + 4096;
    public static final int MAX_LINE = 128;

    public static final byte[] OK = "+OK\r\n".getBytes(StandardCharsets.US_ASCII);
    public static final byte[] PONG = "+PONG\r\n".getBytes(StandardCharsets.US_ASCII);
    public static final byte[] NIL = "$-1\r\n".getBytes(StandardCharsets.US_ASCII);

    public static final class ProtocolException extends IOException {
        public ProtocolException(String msg) { super(msg); }
    }

    private Resp() {}

    private static byte[] readLine(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int prev = -1;
        while (true) {
            int b = in.read();
            if (b == -1) throw new EOFException("stream ended mid-line");
            buf.write(b);
            if (prev == '\r' && b == '\n') break;
            prev = b;
            if (buf.size() > MAX_LINE) throw new ProtocolException("request line too long");
        }
        byte[] line = buf.toByteArray();
        if (line.length > MAX_LINE) throw new ProtocolException("request line too long");
        return line;
    }

    private static int parseLength(byte[] line, char prefix, int maximum) throws ProtocolException {
        if (line.length < 4 || line[0] != (byte) prefix) {
            throw new ProtocolException("expected nonnegative RESP length");
        }
        int digitsLen = line.length - 3;
        if (digitsLen <= 0) throw new ProtocolException("expected nonnegative RESP length");
        long value = 0;
        for (int i = 1; i <= digitsLen; i++) {
            byte c = line[i];
            if (c < '0' || c > '9') throw new ProtocolException("expected nonnegative RESP length");
            value = value * 10 + (c - '0');
            if (value > Integer.MAX_VALUE) throw new ProtocolException("RESP length exceeds limit");
        }
        if (value > maximum) throw new ProtocolException("RESP length exceeds limit");
        return (int) value;
    }

    private static byte[] readExact(InputStream in, int n) throws IOException {
        byte[] out = new byte[n];
        int off = 0;
        while (off < n) {
            int r = in.read(out, off, n - off);
            if (r == -1) throw new EOFException("stream ended mid-bulk");
            off += r;
        }
        return out;
    }

    public static List<byte[]> readRequest(InputStream in) throws IOException {
        byte[] line = readLine(in);
        int size = line.length;
        int count = parseLength(line, '*', MAX_ARGS);
        if (count == 0) throw new ProtocolException("empty command");
        List<byte[]> args = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            byte[] header = readLine(in);
            int length = parseLength(header, '$', MAX_BULK);
            size += header.length + length + 2;
            if (size > MAX_REQUEST) throw new ProtocolException("request exceeds limit");
            byte[] payload = readExact(in, length + 2);
            if (payload[length] != '\r' || payload[length + 1] != '\n') {
                throw new ProtocolException("invalid bulk terminator");
            }
            byte[] body = new byte[length];
            System.arraycopy(payload, 0, body, 0, length);
            args.add(body);
        }
        return args;
    }

    public static byte[] bulk(byte[] value) {
        if (value == null) return NIL;
        byte[] prefix = ("$" + value.length + "\r\n").getBytes(StandardCharsets.US_ASCII);
        byte[] out = new byte[prefix.length + value.length + 2];
        System.arraycopy(prefix, 0, out, 0, prefix.length);
        System.arraycopy(value, 0, out, prefix.length, value.length);
        out[out.length - 2] = '\r';
        out[out.length - 1] = '\n';
        return out;
    }

    public static byte[] integer(long value) {
        return (":" + value + "\r\n").getBytes(StandardCharsets.US_ASCII);
    }

    public static byte[] error(String message) {
        return ("-ERR " + message + "\r\n").getBytes(StandardCharsets.US_ASCII);
    }
}
