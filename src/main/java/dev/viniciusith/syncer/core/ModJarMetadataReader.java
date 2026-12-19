package dev.viniciusith.syncer.core;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Reads mod metadata TOML entries from a jar archive without loading any jar code.
 */
public final class ModJarMetadataReader {
    private static final List<String> METADATA_ENTRIES = List.of(
            "META-INF/neoforge.mods.toml",
            "META-INF/mods.toml"
    );

    private ModJarMetadataReader() {
    }

    public static Optional<ModJarMetadata> read(Path jarPath) {
        if (jarPath == null) {
            return Optional.empty();
        }
        try (ZipFile zip = new ZipFile(jarPath.toFile())) {
            for (String metadataPath : METADATA_ENTRIES) {
                ZipEntry entry = zip.getEntry(metadataPath);
                if (entry == null || entry.isDirectory()) {
                    continue;
                }
                Optional<ModJarMetadata> parsed = parseEntry(zip, entry);
                if (parsed.isPresent()) {
                    return parsed;
                }
            }
        } catch (Exception e) {
            return Optional.empty();
        }
        return Optional.empty();
    }

    private static Optional<ModJarMetadata> parseEntry(ZipFile zip, ZipEntry entry) {
        try (InputStream in = zip.getInputStream(entry)) {
            byte[] bytes = readBounded(in);
            if (bytes == null) {
                return Optional.empty();
            }
            return extractMetadata(new String(bytes, StandardCharsets.UTF_8));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    private static byte[] readBounded(InputStream in) throws IOException {
        long limit = SyncProtocol.MAX_MANIFEST_BYTES;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        long total = 0;
        int read;
        while ((read = in.read(buffer)) != -1) {
            total += read;
            if (total > limit) {
                return null;
            }
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    private static Optional<ModJarMetadata> extractMetadata(String toml) {
        List<Map<String, String>> modTables = parseModTables(toml);
        Set<String> modIds = new LinkedHashSet<>();
        String displayName = null;
        String version = null;
        for (Map<String, String> table : modTables) {
            String modId = table.get("modId");
            if (modId == null || modId.isBlank()) {
                continue;
            }
            modIds.add(modId.trim());
            if (displayName == null) {
                String candidate = table.get("displayName");
                if (candidate != null && !candidate.isBlank()) {
                    displayName = candidate.trim();
                }
            }
            if (version == null) {
                String candidate = table.get("version");
                if (candidate != null && !candidate.isBlank()) {
                    version = candidate.trim();
                }
            }
        }
        if (modIds.isEmpty()) {
            return Optional.empty();
        }
        List<String> ids = new ArrayList<>(modIds);
        if (displayName == null) {
            displayName = ids.get(0);
        }
        if (version == null) {
            version = "";
        }
        return Optional.of(new ModJarMetadata(ids, displayName, version));
    }

    private static List<Map<String, String>> parseModTables(String toml) {
        List<Map<String, String>> tables = new ArrayList<>();
        String[] lines = toml.split("\\R", -1);
        Map<String, String> current = null;
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                continue;
            }
            if (trimmed.startsWith("[")) {
                String header = stripComment(trimmed).trim();
                if (header.startsWith("[[") && header.endsWith("]]")) {
                    String name = header.substring(2, header.length() - 2).trim();
                    if (isModsTableName(name)) {
                        current = new LinkedHashMap<>();
                        tables.add(current);
                    } else {
                        current = null;
                    }
                } else if (header.startsWith("[") && header.endsWith("]")) {
                    current = null;
                }
                continue;
            }
            if (current == null) {
                continue;
            }
            int equals = indexOfOutsideQuotes(line, '=');
            if (equals < 0) {
                continue;
            }
            String key = unquoteKey(line.substring(0, equals).trim());
            String valuePart = line.substring(equals + 1).trim();
            if (key.isEmpty() || valuePart.isEmpty()) {
                continue;
            }
            if (valuePart.startsWith("\"\"\"") || valuePart.startsWith("'''")) {
                String delimiter = valuePart.substring(0, 3);
                i = parseMultilineValue(lines, i, valuePart, delimiter, current, key);
            } else if (valuePart.startsWith("\"")) {
                String parsed = parseBasicString(valuePart);
                if (parsed != null) {
                    current.put(key, parsed);
                }
            } else if (valuePart.startsWith("'")) {
                int close = valuePart.indexOf('\'', 1);
                if (close >= 0) {
                    current.put(key, valuePart.substring(1, close));
                }
            } else {
                String bare = stripComment(valuePart).trim();
                if (!bare.isEmpty()) {
                    current.put(key, bare);
                }
            }
        }
        return tables;
    }

    private static int parseMultilineValue(String[] lines, int lineIndex, String valuePart,
                                           String delimiter, Map<String, String> current, String key) {
        int close = valuePart.indexOf(delimiter, 3);
        if (close >= 0) {
            String raw = valuePart.substring(3, close);
            current.put(key, delimiter.startsWith("\"") ? unescapeBasic(raw) : raw);
            return lineIndex;
        }
        StringBuilder raw = new StringBuilder();
        String remainder = valuePart.substring(3);
        if (!remainder.isEmpty()) {
            raw.append(remainder);
        }
        for (int i = lineIndex + 1; i < lines.length; i++) {
            String line = lines[i];
            int end = line.indexOf(delimiter);
            if (end >= 0) {
                if (raw.length() > 0 && raw.charAt(raw.length() - 1) != '\n' && !remainder.isEmpty()) {
                    raw.append('\n');
                }
                raw.append(line, 0, end);
                String value = delimiter.startsWith("\"") ? unescapeBasic(raw.toString()) : raw.toString();
                current.put(key, value);
                return i;
            }
            if (raw.length() > 0) {
                raw.append('\n');
            }
            raw.append(line);
        }
        return lines.length;
    }

    private static boolean isModsTableName(String name) {
        return name.equals("mods") || name.equals("\"mods\"") || name.equals("'mods'");
    }

    private static String unquoteKey(String key) {
        if (key.length() >= 2 && key.charAt(0) == '"' && key.charAt(key.length() - 1) == '"') {
            return unescapeBasic(key.substring(1, key.length() - 1));
        }
        if (key.length() >= 2 && key.charAt(0) == '\'' && key.charAt(key.length() - 1) == '\'') {
            return key.substring(1, key.length() - 1);
        }
        return key;
    }

    private static String parseBasicString(String value) {
        if (value.length() < 2 || value.charAt(0) != '"') {
            return null;
        }
        StringBuilder raw = new StringBuilder();
        for (int i = 1; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\\') {
                if (i + 1 >= value.length()) {
                    return null;
                }
                raw.append(c).append(value.charAt(++i));
            } else if (c == '"') {
                return unescapeBasic(raw.toString());
            } else {
                raw.append(c);
            }
        }
        return null;
    }

    private static String unescapeBasic(String value) {
        StringBuilder result = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c != '\\' || i + 1 >= value.length()) {
                result.append(c);
                continue;
            }
            char escaped = value.charAt(++i);
            switch (escaped) {
                case '"' -> result.append('"');
                case '\\' -> result.append('\\');
                case 'b' -> result.append('\b');
                case 't' -> result.append('\t');
                case 'n' -> result.append('\n');
                case 'f' -> result.append('\f');
                case 'r' -> result.append('\r');
                case 'u', 'U' -> {
                    int length = escaped == 'u' ? 4 : 8;
                    if (i + length >= value.length()) {
                        result.append(escaped);
                        break;
                    }
                    String hex = value.substring(i + 1, i + 1 + length);
                    try {
                        int codePoint = Integer.parseInt(hex, 16);
                        result.appendCodePoint(codePoint);
                        i += length;
                    } catch (IllegalArgumentException e) {
                        result.append(escaped);
                    }
                }
                default -> result.append(escaped);
            }
        }
        return result.toString();
    }

    private static int indexOfOutsideQuotes(String line, char target) {
        boolean inBasic = false;
        boolean inLiteral = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (inBasic) {
                if (c == '\\') {
                    i++;
                } else if (c == '"') {
                    inBasic = false;
                }
            } else if (inLiteral) {
                if (c == '\'') {
                    inLiteral = false;
                }
            } else if (c == '"') {
                inBasic = true;
            } else if (c == '\'') {
                inLiteral = true;
            } else if (c == target) {
                return i;
            }
        }
        return -1;
    }

    private static String stripComment(String line) {
        boolean inBasic = false;
        boolean inLiteral = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (inBasic) {
                if (c == '\\') {
                    i++;
                } else if (c == '"') {
                    inBasic = false;
                }
            } else if (inLiteral) {
                if (c == '\'') {
                    inLiteral = false;
                }
            } else if (c == '"') {
                inBasic = true;
            } else if (c == '\'') {
                inLiteral = true;
            } else if (c == '#') {
                return line.substring(0, i);
            }
        }
        return line;
    }
}
