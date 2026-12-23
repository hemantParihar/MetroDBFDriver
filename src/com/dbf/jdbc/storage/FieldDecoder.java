package com.dbf.jdbc.storage;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

/**
 * Pure field decoder - converts raw bytes to Java objects
 * No navigation, no I/O, no memo handling
 *
 * <p>Numeric, date and logical fields are decoded straight from the record
 * bytes, the way Harbour's {@code hb_dbfGetValue()} / {@code hb_valStrnToNum()}
 * do, instead of building a String, trimming it and re-parsing it. These were
 * the dominant costs of a table scan (profiled: String construction, trim and
 * {@code FloatingDecimal.parseDouble}). Every fast path returns a value
 * bit-identical to the original String-based decoding; any input outside the
 * fast path's proven-exact domain falls back to that original code.
 */
public class FieldDecoder {
    private final Charset charset;
    // Digits, sign, '.', and space encode to their ASCII bytes (true for every
    // single-byte code page and UTF-8), so numeric text can be read as bytes.
    private final boolean asciiDigits;

    /** Exact powers of ten (all exactly representable as doubles up to 1e22). */
    private static final double[] POW10 = {
        1e0, 1e1, 1e2, 1e3, 1e4, 1e5, 1e6, 1e7, 1e8, 1e9, 1e10, 1e11,
        1e12, 1e13, 1e14, 1e15, 1e16, 1e17, 1e18, 1e19, 1e20, 1e21, 1e22
    };

    // Small per-decoder cache of yyyymmdd -> epoch millis: ledger/sales tables
    // repeat the same dates row after row, and building a java.sql.Date through
    // LocalDate + calendar normalization is costly. A fresh (mutable) Date is
    // still returned for every value. Decoders are per reader, single-threaded.
    private final int[] dateKeys = new int[256];
    private final long[] dateMillis = new long[256];

    private boolean trimTrailingSpaces = false;

    public FieldDecoder(Charset charset) {
        this.charset = charset;
        this.asciiDigits = isAsciiCompatible(charset);
    }

    /**
     * {@code matchJet=true}: CHAR values lose their trailing pad spaces when read,
     * as the Microsoft dBase driver (Jet) returns them. Leading spaces are kept.
     */
    void setTrimTrailingSpaces(boolean trim) {
        this.trimTrailingSpaces = trim;
    }

    public Object decode(byte[] recordData, DbfField field) {
        int offset = field.getOffset();
        int length = field.getLength();

        if (offset + length > recordData.length) {
            return null;
        }

        char type = field.getType();

        // Character: return the bytes EXACTLY as stored (no trim) unless the
        // connection asked for Jet behaviour (matchJet); NULL only when wholly blank. Decoded straight from recordData -- no intermediate copy.
        if (type == 'C') {
            if (isBlank(recordData, offset, length)) {
                return null;
            }
            if (trimTrailingSpaces) {
                if (asciiDigits) {
                    while (recordData[offset + length - 1] == ' ') length--; // not blank -> stops
                } else {
                    return new String(recordData, offset, length, charset).replaceAll(" +$", "");
                }
            }
            return new String(recordData, offset, length, charset);
        }

        if (asciiDigits) {
            switch (type) {
                case 'N': // Numeric
                case 'F': // Float
                    return decodeNumeric(recordData, offset, length, field);
                case 'D': // Date (YYYYMMDD)
                    return decodeDate(recordData, offset, length);
                case 'L': // Logical (Y/y/T/t = true)
                    return decodeLogical(recordData, offset, length);
                default:
                    break;
            }
        }
        return decodeViaString(recordData, offset, length, field);
    }

    /**
     * The original String-based decoding; the reference semantics for every
     * fast path above, and the fallback for anything they don't handle.
     */
    private Object decodeViaString(byte[] recordData, int offset, int length, DbfField field) {
        String str = new String(recordData, offset, length, charset).trim();

        switch (field.getType()) {
            case 'N': // Numeric
            case 'F': // Float
                if (str.isEmpty()) return null;
                try {
                    if (field.getDecimalCount() > 0 || str.indexOf('.') >= 0) {
                        return Double.parseDouble(str);
                    }
                    return Long.parseLong(str);
                } catch (NumberFormatException e) {
                    return null;
                }

            case 'D': // Date (YYYYMMDD)
                return parseDbfDate(str);

            case 'L': // Logical (Y/y/T/t = true)
                if (str.length() > 0) {
                    char c = str.charAt(0);
                    return c == 'Y' || c == 'y' || c == 'T' || c == 't';
                }
                return false;

            case 'I': // Integer (4 bytes)
                if (str.isEmpty()) return null;
                try {
                    return Integer.parseInt(str);
                } catch (NumberFormatException e) {
                    return null;
                }

            case 'O': // Double
                if (str.isEmpty()) return null;
                try {
                    return Double.parseDouble(str);
                } catch (NumberFormatException e) {
                    return null;
                }

            default:
                return str;
        }
    }

    // ==================== in-buffer fast paths ====================

    /**
     * Parses a right-justified xBase number in place: optional sign, digits,
     * optional '.', digits. Result type follows the original rules (Double when
     * the field has decimals or the text has a '.', else Long). Exactness: a
     * double is produced as {@code mantissa / 10^fractionDigits} only when the
     * mantissa has at most 15 significant digits (&lt; 2^53) and the power of ten
     * is exact, so the single correctly-rounded IEEE division equals
     * {@code Double.parseDouble} of the same text.
     */
    private Object decodeNumeric(byte[] b, int offset, int length, DbfField field) {
        int i = offset;
        int end = offset + length;
        while (i < end && (b[i] & 0xFF) <= ' ') i++;          // String.trim() semantics
        while (end > i && (b[end - 1] & 0xFF) <= ' ') end--;
        if (i == end) {
            return null;
        }
        boolean negative = false;
        if (b[i] == '-' || b[i] == '+') {
            negative = b[i] == '-';
            i++;
        }
        long mantissa = 0;
        int significant = 0;
        int digits = 0;
        int fraction = 0;
        boolean dot = false;
        for (; i < end; i++) {
            int c = b[i];
            if (c >= '0' && c <= '9') {
                digits++;
                if (dot) fraction++;
                if (mantissa != 0 || c != '0') significant++;
                mantissa = mantissa * 10 + (c - '0');
                if (significant > 18) {
                    return decodeViaString(b, offset, length, field); // would overflow
                }
            } else if (c == '.' && !dot) {
                dot = true;
            } else {
                // '*' overflow marker, embedded space, exponent, NaN, ... -> exact old behaviour
                return decodeViaString(b, offset, length, field);
            }
        }
        if (digits == 0) {
            return decodeViaString(b, offset, length, field);    // "-", ".", "+." etc.
        }
        if (field.getDecimalCount() > 0 || dot) {
            if (significant > 15 || fraction >= POW10.length) {
                return decodeViaString(b, offset, length, field);
            }
            double v = (double) mantissa / POW10[fraction];
            return negative ? -v : v;
        }
        return negative ? -mantissa : mantissa;
    }

    /** YYYYMMDD from the bytes; null for blank or anything that isn't a valid date. */
    private Object decodeDate(byte[] b, int offset, int length) {
        int i = offset;
        int end = offset + length;
        while (i < end && (b[i] & 0xFF) <= ' ') i++;
        while (end > i && (b[end - 1] & 0xFF) <= ' ') end--;
        if (end - i != 8) {
            return null;
        }
        int key = 0;
        for (int k = i; k < end; k++) {
            int c = b[k];
            if (c < '0' || c > '9') return null;
            key = key * 10 + (c - '0');
        }
        int slot = (key ^ (key >>> 8)) & 0xFF;
        if (dateKeys[slot] == key && key != 0) {
            return new java.sql.Date(dateMillis[slot]);
        }
        try {
            java.sql.Date d = java.sql.Date.valueOf(
                java.time.LocalDate.of(key / 10000, (key / 100) % 100, key % 100));
            dateKeys[slot] = key;
            dateMillis[slot] = d.getTime();
            return d;
        } catch (RuntimeException e) {
            return null; // e.g. 20251399, 00000000
        }
    }

    /** First non-blank byte decides: Y/y/T/t true, anything else (incl. blank or '?') false. */
    private static Object decodeLogical(byte[] b, int offset, int length) {
        for (int i = offset, end = offset + length; i < end; i++) {
            int c = b[i] & 0xFF;
            if (c > ' ') {
                return c == 'Y' || c == 'y' || c == 'T' || c == 't';
            }
        }
        return false;
    }

    /** True if every byte in the range is blank (space or below), per String.trim() semantics. */
    private static boolean isBlank(byte[] data, int offset, int length) {
        for (int i = offset, end = offset + length; i < end; i++) {
            if ((data[i] & 0xFF) > ' ') {
                return false;
            }
        }
        return true;
    }

    private static boolean isAsciiCompatible(Charset cs) {
        try {
            String probe = " +-.0123456789TFYNtfyn";
            return java.util.Arrays.equals(probe.getBytes(cs),
                probe.getBytes(StandardCharsets.US_ASCII));
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Parses an 8-char YYYYMMDD date without regex or Calendar; null if not 8 digits. */
    private static java.sql.Date parseDbfDate(String str) {
        if (str.length() != 8) return null;
        for (int i = 0; i < 8; i++) {
            char c = str.charAt(i);
            if (c < '0' || c > '9') return null;
        }
        try {
            int year = Integer.parseInt(str.substring(0, 4));
            int month = Integer.parseInt(str.substring(4, 6));
            int day = Integer.parseInt(str.substring(6, 8));
            return java.sql.Date.valueOf(java.time.LocalDate.of(year, month, day));
        } catch (RuntimeException e) {
            return null;
        }
    }

    public int getMemoBlockNumber(byte[] recordData, DbfField field) {
        int offset = field.getOffset();
        int length = field.getLength();

        if (offset + length > recordData.length) return 0;

        // dBASE III/IV store the block number as ASCII digits in a
        // 10-character field (space-padded)
        String text = new String(recordData, offset, length,
            java.nio.charset.StandardCharsets.US_ASCII).trim();
        if (!text.isEmpty()) {
            boolean digits = true;
            for (int i = 0; i < text.length(); i++) {
                if (!Character.isDigit(text.charAt(i))) {
                    digits = false;
                    break;
                }
            }
            if (digits) {
                try {
                    return Integer.parseInt(text);
                } catch (NumberFormatException ignored) {
                    // fall through to binary interpretation
                }
            }
        }

        // Visual FoxPro uses a 4-byte little-endian binary block number
        if (length == 4) {
            return (recordData[offset] & 0xFF)
                | ((recordData[offset + 1] & 0xFF) << 8)
                | ((recordData[offset + 2] & 0xFF) << 16)
                | ((recordData[offset + 3] & 0xFF) << 24);
        }
        return 0;
    }
}
