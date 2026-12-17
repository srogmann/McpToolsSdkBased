package org.rogmann.mcp2sdk.java;

/**
 * Decoder for the "modified UTF-8" encoding of {@code CONSTANT_Utf8} entries (JVMS 4.4.7).
 *
 * <p>
 * It is <em>not</em> standard UTF-8 and must not be decoded with
 * {@link java.nio.charset.StandardCharsets#UTF_8}: the {@code NUL} character is written as
 * {@code C0 80}, supplementary characters are written as a surrogate pair of two 3-byte
 * sequences (6 bytes in total), and 4-byte sequences never occur. A decoder that accepts the
 * standard form would silently mis-read such entries; this one refuses everything the format does
 * not allow.
 * </p>
 */
public final class ModifiedUtf8 {

    /** Lead-byte mask of a 2-byte sequence. */
    private static final int TWO_BYTE_MASK = 0xE0;

    /** Lead-byte value of a 2-byte sequence. */
    private static final int TWO_BYTE_LEAD = 0xC0;

    /** Lead-byte mask of a 3-byte sequence. */
    private static final int THREE_BYTE_MASK = 0xF0;

    /** Lead-byte value of a 3-byte sequence. */
    private static final int THREE_BYTE_LEAD = 0xE0;

    /** Continuation-byte prefix. */
    private static final int CONTINUATION_PREFIX = 0x80;

    /** Continuation-byte mask. */
    private static final int CONTINUATION_MASK = 0xC0;

    private ModifiedUtf8() {
        // Utility class
    }

    /**
     * Decodes {@code length} bytes of a modified UTF-8 sequence.
     *
     * @param data   byte array holding the sequence
     * @param offset first byte of the sequence
     * @param length number of bytes of the sequence
     * @return the decoded string (surrogate halves are kept as they are)
     * @throws ClassFormatException if the bytes are not valid modified UTF-8
     */
    public static String decode(byte[] data, int offset, int length) throws ClassFormatException {
        if (offset < 0 || length < 0 || offset + length > data.length) {
            throw new ClassFormatException("modified UTF-8 sequence (" + length + " bytes at "
                    + offset + ") runs past the end of the data (" + data.length + " bytes)");
        }
        StringBuilder sb = new StringBuilder(length);
        int index = offset;
        int end = offset + length;
        while (index < end) {
            int first = data[index] & 0xFF;
            if (first == 0x00) {
                throw new ClassFormatException("raw 0x00 byte at sequence offset "
                        + (index - offset) + " (NUL must be encoded as C0 80)");
            }
            if (first < 0x80) {
                sb.append((char) first);
                index++;
            } else if ((first & TWO_BYTE_MASK) == TWO_BYTE_LEAD) {
                if (index + 1 >= end) {
                    throw new ClassFormatException("truncated 2-byte sequence at sequence offset "
                            + (index - offset));
                }
                int second = data[index + 1] & 0xFF;
                requireContinuation(second, index + 1 - offset);
                int value = ((first & 0x1F) << 6) | (second & 0x3F);
                if (value != 0 && value < 0x80) {
                    throw new ClassFormatException("overlong 2-byte sequence at sequence offset "
                            + (index - offset));
                }
                sb.append((char) value);
                index += 2;
            } else if ((first & THREE_BYTE_MASK) == THREE_BYTE_LEAD) {
                if (index + 2 >= end) {
                    throw new ClassFormatException("truncated 3-byte sequence at sequence offset "
                            + (index - offset));
                }
                int second = data[index + 1] & 0xFF;
                int third = data[index + 2] & 0xFF;
                requireContinuation(second, index + 1 - offset);
                requireContinuation(third, index + 2 - offset);
                int value = ((first & 0x0F) << 12) | ((second & 0x3F) << 6) | (third & 0x3F);
                if (value < 0x800) {
                    throw new ClassFormatException("overlong 3-byte sequence at sequence offset "
                            + (index - offset));
                }
                sb.append((char) value);
                index += 3;
            } else {
                throw new ClassFormatException("invalid lead byte 0x" + Integer.toHexString(first)
                        + " at sequence offset " + (index - offset)
                        + " (modified UTF-8 has no 4-byte sequences)");
            }
        }
        return sb.toString();
    }

    /**
     * Verifies that a byte is a continuation byte ({@code 10xxxxxx}).
     *
     * @param value      the byte value
     * @param offset     offset inside the sequence, for the message
     * @throws ClassFormatException if it is not a continuation byte
     */
    private static void requireContinuation(int value, int offset) throws ClassFormatException {
        if ((value & CONTINUATION_MASK) != CONTINUATION_PREFIX) {
            throw new ClassFormatException("bad continuation byte 0x" + Integer.toHexString(value)
                    + " at sequence offset " + offset);
        }
    }
}
