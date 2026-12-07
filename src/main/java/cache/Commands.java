package cache;

import java.nio.charset.StandardCharsets;
import java.util.List;

/** Dispatches a parsed RESP request against the Store, returning a RESP reply. */
public final class Commands {
    private static final long INT_MAX = Long.MAX_VALUE;
    private static final long INT_MIN = Long.MIN_VALUE;

    private Commands() {}

    static long parseNumber(byte[] raw) {
        if (raw.length == 0) throw new IllegalArgumentException("value is not an integer or out of range");
        int start = (raw[0] == '-') ? 1 : 0;
        if (start == raw.length) throw new IllegalArgumentException("value is not an integer or out of range");
        if (raw.length - start > 19) {
            throw new IllegalArgumentException("value is not an integer or out of range");
        }
        for (int i = start; i < raw.length; i++) {
            if (raw[i] < '0' || raw[i] > '9') {
                throw new IllegalArgumentException("value is not an integer or out of range");
            }
        }
        try {
            return Long.parseLong(new String(raw, StandardCharsets.US_ASCII));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("value is not an integer or out of range");
        }
    }

    static long parseDuration(byte[] raw, boolean seconds) {
        long value = parseNumber(raw);
        if (seconds) {
            if (value > INT_MAX / 1000 || value < INT_MIN / 1000) {
                throw new IllegalArgumentException("expiration is out of range");
            }
            value *= 1000;
        }
        return value;
    }

    public static byte[] dispatch(Store store, List<byte[]> args) {
        try {
            if (args.isEmpty()) throw new IllegalArgumentException("empty command");
            Bytes cmdBytes = Bytes.of(args.get(0));
            int count = args.size() - 1;

            if (cmdBytes.equalsAsciiUpper("PING") && (count == 0 || count == 1)) {
                return count == 1 ? Resp.bulk(args.get(1)) : Resp.PONG;
            }
            if (cmdBytes.equalsAsciiUpper("ECHO") && count == 1) {
                return Resp.bulk(args.get(1));
            }
            if (cmdBytes.equalsAsciiUpper("GET") && count == 1) {
                return Resp.bulk(store.get(Bytes.of(args.get(1))));
            }
            if (cmdBytes.equalsAsciiUpper("SET") && count >= 2) {
                return handleSet(store, args);
            }
            if (cmdBytes.equalsAsciiUpper("DEL") && count >= 1) {
                int deleted = 0;
                for (int i = 1; i < args.size(); i++) {
                    Bytes k = Bytes.of(args.get(i));
                    if (store.exists(k)) deleted += store.delete(k);
                }
                return Resp.integer(deleted);
            }
            if (cmdBytes.equalsAsciiUpper("EXISTS") && count >= 1) {
                int found = 0;
                for (int i = 1; i < args.size(); i++) {
                    if (store.exists(Bytes.of(args.get(i)))) found++;
                }
                return Resp.integer(found);
            }
            if (cmdBytes.equalsAsciiUpper("TTL") && count == 1) {
                return Resp.integer(store.ttl(Bytes.of(args.get(1)), false));
            }
            if (cmdBytes.equalsAsciiUpper("PTTL") && count == 1) {
                return Resp.integer(store.ttl(Bytes.of(args.get(1)), true));
            }
            if (cmdBytes.equalsAsciiUpper("EXPIRE") && count == 2) {
                long ttlMs = parseDuration(args.get(2), true);
                return Resp.integer(store.expire(Bytes.of(args.get(1)), ttlMs));
            }
            if (cmdBytes.equalsAsciiUpper("PEXPIRE") && count == 2) {
                long ttlMs = parseDuration(args.get(2), false);
                return Resp.integer(store.expire(Bytes.of(args.get(1)), ttlMs));
            }
            if (cmdBytes.equalsAsciiUpper("PERSIST") && count == 1) {
                return Resp.integer(store.persist(Bytes.of(args.get(1))));
            }
            if (cmdBytes.equalsAsciiUpper("DBSIZE") && count == 0) {
                store.sweep();
                return Resp.integer(store.size());
            }
            if (cmdBytes.equalsAsciiUpper("FLUSHDB") && count == 0) {
                store.clear();
                return Resp.OK;
            }
            if (cmdBytes.equalsAsciiUpper("SELECT") && count == 1) {
                if (parseNumber(args.get(1)) != 0) {
                    throw new IllegalArgumentException("only database 0 is supported");
                }
                return Resp.OK;
            }
            if (cmdBytes.equalsAsciiUpper("CLIENT") && count == 3
                    && Bytes.of(args.get(1)).equalsAsciiUpper("SETINFO")
                    && (Bytes.of(args.get(2)).equalsAsciiUpper("LIB-NAME")
                        || Bytes.of(args.get(2)).equalsAsciiUpper("LIB-VER"))) {
                return Resp.OK;
            }
            throw new IllegalArgumentException("unknown command, unsupported option, or wrong argument count");
        } catch (IllegalArgumentException e) {
            return Resp.error(e.getMessage());
        }
    }

    private static byte[] handleSet(Store store, List<byte[]> args) {
        Bytes key = Bytes.of(args.get(1));
        byte[] value = args.get(2);
        Long ttlMs = null;
        String condition = null;
        int i = 3;
        while (i < args.size()) {
            Bytes option = Bytes.of(args.get(i));
            if ((option.equalsAsciiUpper("NX") || option.equalsAsciiUpper("XX")) && condition == null) {
                condition = option.equalsAsciiUpper("NX") ? "NX" : "XX";
            } else if ((option.equalsAsciiUpper("EX") || option.equalsAsciiUpper("PX")) && ttlMs == null) {
                i++;
                if (i >= args.size()) throw new IllegalArgumentException("syntax error");
                boolean seconds = option.equalsAsciiUpper("EX");
                ttlMs = parseDuration(args.get(i), seconds);
                if (ttlMs <= 0) throw new IllegalArgumentException("invalid expire time in SET");
            } else {
                throw new IllegalArgumentException("syntax error");
            }
            i++;
        }
        return store.set(key, value, ttlMs, condition) ? Resp.OK : Resp.bulk(null);
    }
}
