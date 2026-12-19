package dev.viniciusith.syncer.core;

/**
 * Internal validation helpers for the core JSON models.
 */
final class Validation {
    private Validation() {
    }

    static void requireNonBlank(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " must not be blank");
        }
    }

    static void requireNonNull(Object value, String field) {
        if (value == null) {
            throw new IllegalArgumentException(field + " must not be null");
        }
    }

    static String requireSha256(String value, String field) {
        if (!isSha256Hex(value)) {
            throw new IllegalArgumentException(field + " must be 64 lowercase hexadecimal characters");
        }
        return value;
    }

    static boolean isSha256Hex(String value) {
        if (value == null || value.length() != 64) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) {
                return false;
            }
        }
        return true;
    }

    static long requireSize(long size, long max, String field) {
        if (size < 0) {
            throw new IllegalArgumentException(field + " must not be negative");
        }
        if (size > max) {
            throw new IllegalArgumentException(field + " exceeds maximum allowed size of " + max + " bytes");
        }
        return size;
    }

    static int requireProtocol(int protocol) {
        if (protocol != SyncProtocol.PROTOCOL_VERSION) {
            throw new IllegalArgumentException(
                    "Unsupported protocol version: " + protocol + " (expected " + SyncProtocol.PROTOCOL_VERSION + ")");
        }
        return protocol;
    }
}
