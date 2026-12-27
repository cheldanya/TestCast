package io.github.cheldanya.testcast.cast;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/** Minimal Cast V2 protobuf message codec (cast_channel.proto). */
public final class CastV2Message {
    public static final int PAYLOAD_STRING = 0;
    public static final int PAYLOAD_BINARY = 1;
    public static final int MAX_FRAME_BYTES = 4 * 1024 * 1024;

    public int protocolVersion = 0;
    public String sourceId = "";
    public String destinationId = "";
    public String namespace = "";
    public int payloadType = PAYLOAD_STRING;
    public String payloadUtf8 = "";
    public byte[] payloadBinary;

    public static CastV2Message stringMessage(String source, String destination,
                                               String namespace, String payload) {
        CastV2Message message = new CastV2Message();
        message.sourceId = source;
        message.destinationId = destination;
        message.namespace = namespace;
        message.payloadType = PAYLOAD_STRING;
        message.payloadUtf8 = payload == null ? "" : payload;
        return message;
    }

    public static CastV2Message binaryMessage(String source, String destination,
                                               String namespace, byte[] payload) {
        CastV2Message message = new CastV2Message();
        message.sourceId = source;
        message.destinationId = destination;
        message.namespace = namespace;
        message.payloadType = PAYLOAD_BINARY;
        message.payloadBinary = payload == null ? new byte[0] : payload.clone();
        return message;
    }

    public byte[] encode() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        writeVarintField(bytes, 1, protocolVersion);
        writeStringField(bytes, 2, sourceId);
        writeStringField(bytes, 3, destinationId);
        writeStringField(bytes, 4, namespace);
        writeVarintField(bytes, 5, payloadType);
        if (payloadType == PAYLOAD_BINARY) {
            writeBytesField(bytes, 7, payloadBinary == null ? new byte[0] : payloadBinary);
        } else {
            writeStringField(bytes, 6, payloadUtf8);
        }
        return bytes.toByteArray();
    }

    public static CastV2Message decode(byte[] encoded) throws IOException {
        CastV2Message result = new CastV2Message();
        ByteArrayInputStream in = new ByteArrayInputStream(encoded);
        while (in.available() > 0) {
            long tag = readVarint(in);
            if (tag == 0) throw new IOException("Invalid protobuf tag");
            int field = (int) (tag >>> 3);
            int wire = (int) (tag & 7);
            switch (field) {
                case 1:
                    requireWire(wire, 0);
                    result.protocolVersion = (int) readVarint(in);
                    break;
                case 2:
                    requireWire(wire, 2);
                    result.sourceId = readString(in);
                    break;
                case 3:
                    requireWire(wire, 2);
                    result.destinationId = readString(in);
                    break;
                case 4:
                    requireWire(wire, 2);
                    result.namespace = readString(in);
                    break;
                case 5:
                    requireWire(wire, 0);
                    result.payloadType = (int) readVarint(in);
                    break;
                case 6:
                    requireWire(wire, 2);
                    result.payloadUtf8 = readString(in);
                    result.payloadType = PAYLOAD_STRING;
                    break;
                case 7:
                    requireWire(wire, 2);
                    result.payloadBinary = readBytes(in);
                    result.payloadType = PAYLOAD_BINARY;
                    break;
                default:
                    skipField(in, wire);
                    break;
            }
        }
        if (result.sourceId.isEmpty() || result.destinationId.isEmpty()
                || result.namespace.isEmpty()) {
            throw new IOException("Cast V2 message is missing a required field");
        }
        return result;
    }

    public static byte[] readFrame(DataInputStream input) throws IOException {
        int length;
        try {
            length = input.readInt();
        } catch (EOFException eof) {
            return null;
        }
        if (length <= 0 || length > MAX_FRAME_BYTES) {
            throw new IOException("Invalid Cast V2 frame length: " + length);
        }
        byte[] frame = new byte[length];
        input.readFully(frame);
        return frame;
    }

    public static void writeFrame(DataOutputStream output, CastV2Message message)
            throws IOException {
        byte[] frame = message.encode();
        if (frame.length > MAX_FRAME_BYTES) throw new IOException("Cast V2 frame is too large");
        output.writeInt(frame.length);
        output.write(frame);
        output.flush();
    }

    private static void writeStringField(ByteArrayOutputStream out, int field, String value)
            throws IOException {
        writeBytesField(out, field, (value == null ? "" : value).getBytes(StandardCharsets.UTF_8));
    }

    private static void writeBytesField(ByteArrayOutputStream out, int field, byte[] value)
            throws IOException {
        writeVarint(out, ((long) field << 3) | 2);
        writeVarint(out, value.length);
        out.write(value);
    }

    private static void writeVarintField(ByteArrayOutputStream out, int field, long value)
            throws IOException {
        writeVarint(out, (long) field << 3);
        writeVarint(out, value);
    }

    private static void writeVarint(ByteArrayOutputStream out, long value) {
        while ((value & ~0x7fL) != 0L) {
            out.write((int) ((value & 0x7fL) | 0x80L));
            value >>>= 7;
        }
        out.write((int) value);
    }

    private static long readVarint(ByteArrayInputStream in) throws IOException {
        long value = 0L;
        for (int shift = 0; shift < 64; shift += 7) {
            int b = in.read();
            if (b < 0) throw new EOFException("Truncated protobuf varint");
            value |= (long) (b & 0x7f) << shift;
            if ((b & 0x80) == 0) return value;
        }
        throw new IOException("Malformed protobuf varint");
    }

    private static String readString(ByteArrayInputStream in) throws IOException {
        return new String(readBytes(in), StandardCharsets.UTF_8);
    }

    private static byte[] readBytes(ByteArrayInputStream in) throws IOException {
        long length = readVarint(in);
        if (length < 0 || length > in.available() || length > MAX_FRAME_BYTES) {
            throw new IOException("Invalid protobuf length");
        }
        if (length == 0) return new byte[0];
        byte[] value = new byte[(int) length];
        int read = in.read(value);
        if (read != value.length) throw new EOFException("Truncated protobuf field");
        return value;
    }

    private static void requireWire(int actual, int expected) throws IOException {
        if (actual != expected) throw new IOException("Invalid protobuf wire type");
    }

    private static void skipField(ByteArrayInputStream in, int wire) throws IOException {
        switch (wire) {
            case 0:
                readVarint(in);
                return;
            case 1:
                skip(in, 8);
                return;
            case 2:
                long length = readVarint(in);
                if (length < 0 || length > in.available()) throw new EOFException();
                skip(in, (int) length);
                return;
            case 5:
                skip(in, 4);
                return;
            default:
                throw new IOException("Unsupported protobuf wire type: " + wire);
        }
    }

    private static void skip(ByteArrayInputStream in, int bytes) throws IOException {
        if (bytes < 0 || in.skip(bytes) != bytes) throw new EOFException();
    }

    private CastV2Message() { }
}