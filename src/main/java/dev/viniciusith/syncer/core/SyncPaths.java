package dev.viniciusith.syncer.core;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

/**
 * Validation/normalization helpers for paths stored in manifests and local sync directories.
 */
public final class SyncPaths {
    public static final int MAX_RELATIVE_PATH_LENGTH = 1024;
    public static final int MAX_SEGMENT_LENGTH = 255;
    public static final int MAX_JAR_FILE_NAME_LENGTH = 255;
    public static final int MAX_SERVER_ID_LENGTH = 128;

    private SyncPaths() {
    }

    /**
     * Validates that {@code serverId} is a safe single path segment suitable for
     * use as a file or directory name below Syncer's data directory.
     */
    public static String validateServerId(String serverId) {
        if (serverId == null) {
            throw new IllegalArgumentException("serverId must not be null");
        }
        if (serverId.isEmpty()) {
            throw new IllegalArgumentException("serverId must not be empty");
        }
        if (serverId.length() > MAX_SERVER_ID_LENGTH) {
            throw new IllegalArgumentException(
                    "serverId exceeds maximum length of " + MAX_SERVER_ID_LENGTH);
        }
        if (serverId.equals(".") || serverId.equals("..")) {
            throw new IllegalArgumentException("Invalid serverId: " + serverId);
        }
        for (int i = 0; i < serverId.length(); i++) {
            char c = serverId.charAt(i);
            boolean allowed = isAsciiLetter(c) || (c >= '0' && c <= '9')
                    || c == '-' || c == '_' || c == '.';
            if (!allowed) {
                throw new IllegalArgumentException("serverId contains an invalid character: " + serverId);
            }
        }
        return serverId;
    }

    /**
     * Validates a manifest/config-overlay relative path. The returned value is the
     * already-normalized path (forward slashes, no relative segments).
     */
    public static String validateRelativePath(String path) {
        if (path == null) {
            throw new IllegalArgumentException("Path must not be null");
        }
        if (path.isEmpty()) {
            throw new IllegalArgumentException("Path must not be empty");
        }
        if (path.length() > MAX_RELATIVE_PATH_LENGTH) {
            throw new IllegalArgumentException("Path exceeds maximum length of " + MAX_RELATIVE_PATH_LENGTH);
        }
        if (path.charAt(0) == '/') {
            throw new IllegalArgumentException("Path must be relative: " + path);
        }
        if (path.charAt(path.length() - 1) == '/') {
            throw new IllegalArgumentException("Path must not end with a slash: " + path);
        }
        for (int i = 0; i < path.length(); i++) {
            char c = path.charAt(i);
            if (c == '\\') {
                throw new IllegalArgumentException("Path must not contain backslashes: " + path);
            }
            if (c < 0x20 || c == 0x7f) {
                throw new IllegalArgumentException("Path must not contain control characters");
            }
        }
        String[] segments = path.split("/", -1);
        for (String segment : segments) {
            if (segment.isEmpty()) {
                throw new IllegalArgumentException("Path must not contain empty segments: " + path);
            }
            if (segment.equals(".") || segment.equals("..")) {
                throw new IllegalArgumentException("Path must not contain '.' or '..' segments: " + path);
            }
            if (segment.length() > MAX_SEGMENT_LENGTH) {
                throw new IllegalArgumentException(
                        "Path segment exceeds maximum length of " + MAX_SEGMENT_LENGTH);
            }
            if (segment.length() >= 2 && isAsciiLetter(segment.charAt(0)) && segment.charAt(1) == ':') {
                throw new IllegalArgumentException("Path must not contain a drive letter: " + path);
            }
        }
        return path;
    }

    /**
     * Resolves a validated relative path beneath {@code root}, rejecting containment
     * escapes and symbolic links at any existing component below the root.
     */
    public static Path resolveUnder(Path root, String relativePath) {
        if (root == null) {
            throw new IllegalArgumentException("root must not be null");
        }
        String relative = validateRelativePath(relativePath);
        Path normalizedRoot = root.toAbsolutePath().normalize();
        Path current = normalizedRoot;
        for (String segment : relative.split("/")) {
            current = current.resolve(segment);
            if (Files.isSymbolicLink(current)) {
                throw new IllegalArgumentException("Refusing symbolic link in path: " + relativePath);
            }
        }
        Path resolved = current.normalize();
        if (resolved.equals(normalizedRoot) || !resolved.startsWith(normalizedRoot)) {
            throw new IllegalArgumentException("Path escapes root directory: " + relativePath);
        }
        return resolved;
    }

    /** Returns true if the relative path is a protected Syncer config file. */
    public static boolean isProtectedConfigPath(String relativePath) {
        if (relativePath == null) {
            return false;
        }
        try {
            String valid = validateRelativePath(relativePath);
            return SyncProtocol.PROTECTED_CONFIG_PATHS.contains(valid.toLowerCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /** Validates a bare jar file name (no directory components). */
    public static String validateJarFileName(String fileName) {
        if (fileName == null) {
            throw new IllegalArgumentException("Jar file name must not be null");
        }
        if (fileName.isEmpty()) {
            throw new IllegalArgumentException("Jar file name must not be empty");
        }
        if (fileName.length() > MAX_JAR_FILE_NAME_LENGTH) {
            throw new IllegalArgumentException(
                    "Jar file name exceeds maximum length of " + MAX_JAR_FILE_NAME_LENGTH);
        }
        if (!fileName.endsWith(".jar")) {
            throw new IllegalArgumentException("Jar file name must end with .jar: " + fileName);
        }
        String stem = fileName.substring(0, fileName.length() - 4);
        if (stem.isEmpty() || stem.isBlank() || stem.equals(".") || stem.equals("..")) {
            throw new IllegalArgumentException("Invalid jar file name: " + fileName);
        }
        for (int i = 0; i < fileName.length(); i++) {
            char c = fileName.charAt(i);
            if (c == '/' || c == '\\' || c == ':' || c < 0x20 || c == 0x7f) {
                throw new IllegalArgumentException("Jar file name contains an invalid character: " + fileName);
            }
        }
        return fileName;
    }

    private static boolean isAsciiLetter(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
    }
}
