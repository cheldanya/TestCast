package io.github.cheldanya.testcast.cast;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Small proto2 wire-format helper used for Cast device-auth payloads. */
final class CastProto {
    static final class Message {
        private final Map<Integer, List<Object>> fields = new HashMap<>();

        byte[] bytes(int field) {
            Object value = first(field);
            return value instanceof byte[] ? (byte[]) value : new byte[0];
        }

        long number(int field, long fallback) {
            Object value = first(field);
            return value instanceof Long ? (Long) value : fallback;
        }

        boolean hasField(int field) {
            List<Object> values = fields.get(field);
            return values != null && !values.isEmpty();
        }

        private List<Object> valuesFor(int field) {
            List<Object> values = fields.get(field);
            if (values == null) {
                values = new ArrayList<>();
                fields.put(field, values);
            }
            return values;
        }

        private Object first(int field) {
            List<Object> values = fields.get(field);
            return values == null || values.isEmpty() ? null : values.get(0);
        }

        void addBytes(int field, byte[] value) {
            valuesFor(field).add(value);
        }

        void addNumber(int field, long value) {
            valuesFor(field).add(value);
        }
    }

    static Message parse(byte[] data) throws IOException {
        Message message = new Message();
        ByteArrayInputStream in = new ByteArrayInputStream(data);
        while (in.available() > 0) {
            long tag = readVarint(in);
            if (tag == 0) throw new IOException("Invalid protobuf tag");
            int field = (int) (tag >>> 3);
            int wire = (int) (tag & 7);
            if (wire == 0) {
                message.addNumber(field, readVarint(in));
            } else if (wire == 2) {
                message.addBytes(field, readBytes(in));
            } else if (wire == 1) {
                skip(in, 8);
            } else if (wire == 5) {
                skip(in, 4);
            } else {
                throw new IOException("Unsupported protobuf wire type " + wire);
            }
        }
        return message;
    }

    static byte[] encode(Message message) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (Map.Entry<Integer, List<Object>> entry : message.fields.entrySet()) {
            int field = entry.getKey();
            for (Object value : entry.getValue()) {
                if (value instanceof Long) {
                    writeVarint(out, (long) field << 3);
                    writeVarint(out, (Long) value);
                } else {
                    byte[] bytes = (byte[]) value;
                    writeVarint(out, ((long) field << 3) | 2);
                    writeVarint(out, bytes.length);
                    out.write(bytes);
                }
            }
        }
        return out.toByteArray();
    }

    static Message message() { return new Message(); }

    private static byte[] readBytes(ByteArrayInputStream in) throws IOException {
        long length = readVarint(in);
        if (length < 0 || length > in.available() || length > CastV2Message.MAX_FRAME_BYTES) {
            throw new IOException("Invalid protobuf length");
        }
        if (length == 0) return new byte[0];
        byte[] result = new byte[(int) length];
        if (in.read(result) != result.length) throw new EOFException();
        return result;
    }

    private static long readVarint(ByteArrayInputStream in) throws IOException {
        long value = 0;
        for (int shift = 0; shift < 64; shift += 7) {
            int next = in.read();
            if (next < 0) throw new EOFException();
            value |= (long) (next & 0x7f) << shift;
            if ((next & 0x80) == 0) return value;
        }
        throw new IOException("Malformed varint");
    }

    private static void writeVarint(ByteArrayOutputStream out, long value) {
        while ((value & ~0x7fL) != 0) {
            out.write((int) ((value & 0x7f) | 0x80));
            value >>>= 7;
        }
        out.write((int) value);
    }

    private static void skip(ByteArrayInputStream in, int bytes) throws IOException {
        if (in.skip(bytes) != bytes) throw new EOFException();
    }

    private CastProto() { }
}