package cache;

import java.util.Arrays;

/** Immutable byte-array wrapper usable as a HashMap key. */
public final class Bytes {
    private final byte[] data;
    private final int hash;

    public Bytes(byte[] data) {
        this.data = data;
        this.hash = Arrays.hashCode(data);
    }

    public static Bytes of(byte[] data) {
        return new Bytes(data);
    }

    public static Bytes ofString(String s) {
        return new Bytes(s.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    public byte[] array() {
        return data;
    }

    public int length() {
        return data.length;
    }

    public Bytes upper() {
        byte[] copy = new byte[data.length];
        for (int i = 0; i < data.length; i++) {
            byte b = data[i];
            copy[i] = (b >= 'a' && b <= 'z') ? (byte) (b - 32) : b;
        }
        return new Bytes(copy);
    }

    public boolean equalsAsciiUpper(String ascii) {
        if (data.length != ascii.length()) return false;
        for (int i = 0; i < data.length; i++) {
            byte b = data[i];
            byte u = (b >= 'a' && b <= 'z') ? (byte) (b - 32) : b;
            if (u != (byte) ascii.charAt(i)) return false;
        }
        return true;
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof Bytes b && Arrays.equals(data, b.data);
    }

    @Override
    public int hashCode() {
        return hash;
    }
}
