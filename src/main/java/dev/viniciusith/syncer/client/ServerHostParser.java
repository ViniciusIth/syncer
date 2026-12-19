package dev.viniciusith.syncer.client;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;

/**
 * Extracts the host portion from a Minecraft server address as stored in
 * {@code ServerData.ip}. Supports bare hostnames/IPs, {@code host:port},
 * bracketed IPv6 ({@code [::1]}, {@code [::1]:25565}), IPv6 zone IDs
 * ({@code [fe80::1%4]:25565}, {@code [fe80::1%eth0]}, {@code fe80::1%4}) and
 * unbracketed IPv6 without a port. Bracketed form is canonical whenever an
 * IPv6 literal with a zone ID also has a {@code :port} suffix.
 */
public final class ServerHostParser {
    private static final int MAX_ADDRESS_LENGTH = 512;
    private static final int MAX_HOST_LENGTH = 255;
    private static final int MAX_ZONE_LENGTH = 64;

    private ServerHostParser() {
    }

    /**
     * Returns the host component of {@code serverIp}, suitable for use with
     * {@code SyncHttpClient}. The optional port in the address is validated but
     * not returned; Syncer uses the port advertised by the server instead.
     */
    public static String parseHost(String serverIp) {
        if (serverIp == null) {
            throw new IllegalArgumentException("Server address is missing.");
        }
        String address = serverIp.trim();
        if (address.isEmpty()) {
            throw new IllegalArgumentException("Server address is empty.");
        }
        if (address.length() > MAX_ADDRESS_LENGTH) {
            throw new IllegalArgumentException("Server address is too long.");
        }
        if (address.contains("://")) {
            throw new IllegalArgumentException("Server address must not include a scheme: " + address);
        }
        for (int i = 0; i < address.length(); i++) {
            char c = address.charAt(i);
            if (c <= 0x20 || c == 0x7f) {
                throw new IllegalArgumentException("Server address must not contain whitespace or control characters.");
            }
            if (c == '/' || c == '\\' || c == '?' || c == '#' || c == '@') {
                throw new IllegalArgumentException("Server address contains an invalid character: " + c);
            }
        }

        if (address.startsWith("[")) {
            int close = address.indexOf(']');
            if (close < 0) {
                throw new IllegalArgumentException("Server address is missing a closing ']' for the IPv6 literal.");
            }
            if (address.indexOf('[', 1) >= 0 || address.indexOf(']', close + 1) >= 0) {
                throw new IllegalArgumentException("Server address contains mismatched brackets: " + address);
            }
            String literal = address.substring(1, close);
            if (literal.isEmpty()) {
                throw new IllegalArgumentException("Server address contains an empty IPv6 literal.");
            }
            validateIpv6Literal(literal, address);
            String remainder = address.substring(close + 1);
            if (!remainder.isEmpty()) {
                if (!remainder.startsWith(":")) {
                    throw new IllegalArgumentException(
                            "Unexpected text after IPv6 literal in server address: " + address);
                }
                validatePort(remainder.substring(1), address);
            }
            return literal;
        }
        if (address.indexOf('[') >= 0 || address.indexOf(']') >= 0) {
            throw new IllegalArgumentException("Server address contains mismatched brackets: " + address);
        }

        int firstColon = address.indexOf(':');
        if (firstColon < 0) {
            validateHostname(address);
            return address;
        }
        int lastColon = address.lastIndexOf(':');
        if (firstColon == lastColon) {
            String host = address.substring(0, firstColon);
            if (host.isEmpty()) {
                throw new IllegalArgumentException("Server address is missing a host before ':'.");
            }
            validateHostname(host);
            validatePort(address.substring(firstColon + 1), address);
            return host;
        }

        // Multiple colons without brackets: treat as an unbracketed IPv6 literal.
        int zoneStart = address.indexOf('%');
        if (zoneStart >= 0 && address.indexOf(':', zoneStart) >= 0) {
            throw new IllegalArgumentException(
                    "IPv6 address with a zone ID and port must be enclosed in brackets, "
                            + "for example [fe80::1%4]:25565: " + address);
        }
        validateIpv6Literal(address, address);
        return address;
    }

    private static void validateHostname(String host) {
        if (host.isEmpty()) {
            throw new IllegalArgumentException("Server address is missing a host.");
        }
        if (host.length() > MAX_HOST_LENGTH) {
            throw new IllegalArgumentException("Server host is too long.");
        }
        for (int i = 0; i < host.length(); i++) {
            char c = host.charAt(i);
            boolean allowed = (c >= '0' && c <= '9')
                    || (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || c == '.' || c == '-' || c == '_';
            if (!allowed) {
                throw new IllegalArgumentException("Server host contains an invalid character: " + c);
            }
        }
    }

    private static void validatePort(String portText, String address) {
        if (portText.isEmpty()) {
            throw new IllegalArgumentException("Server address is missing a port after ':': " + address);
        }
        if (portText.length() > 5) {
            throw new IllegalArgumentException("Server address has an invalid port: " + portText);
        }
        for (int i = 0; i < portText.length(); i++) {
            char c = portText.charAt(i);
            if (c < '0' || c > '9') {
                throw new IllegalArgumentException("Server address has an invalid port: " + portText);
            }
        }
        int port;
        try {
            port = Integer.parseInt(portText);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Server address has an invalid port: " + portText, e);
        }
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("Server port must be between 1 and 65535: " + port);
        }
    }

    private static void validateIpv6Literal(String literal, String address) {
        String addressPart = literal;
        int percent = literal.indexOf('%');
        if (percent >= 0) {
            if (literal.indexOf('%', percent + 1) >= 0) {
                throw new IllegalArgumentException("Invalid IPv6 zone ID in server address: " + address);
            }
            addressPart = literal.substring(0, percent);
            validateZoneId(literal.substring(percent + 1), address);
        }
        if (addressPart.isEmpty() || addressPart.indexOf(':') < 0) {
            throw new IllegalArgumentException("Invalid IPv6 literal in server address: " + address);
        }
        for (int i = 0; i < addressPart.length(); i++) {
            char c = addressPart.charAt(i);
            boolean allowed = (c >= '0' && c <= '9')
                    || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F')
                    || c == ':' || c == '.';
            if (!allowed) {
                throw new IllegalArgumentException("Invalid IPv6 literal in server address: " + address);
            }
        }
        try {
            if (!(InetAddress.getByName(addressPart) instanceof Inet6Address)) {
                throw new IllegalArgumentException("Invalid IPv6 literal in server address: " + address);
            }
        } catch (UnknownHostException e) {
            throw new IllegalArgumentException("Invalid IPv6 literal in server address: " + address, e);
        }
    }

    private static void validateZoneId(String zone, String address) {
        if (zone.isEmpty()) {
            throw new IllegalArgumentException(
                    "IPv6 zone ID must not be empty in server address: " + address);
        }
        if (zone.length() > MAX_ZONE_LENGTH) {
            throw new IllegalArgumentException("IPv6 zone ID is too long in server address: " + address);
        }
        boolean allDigits = true;
        for (int i = 0; i < zone.length(); i++) {
            char c = zone.charAt(i);
            if (c >= '0' && c <= '9') {
                continue;
            }
            allDigits = false;
            boolean allowed = (c >= 'a' && c <= 'z')
                    || (c >= 'A' && c <= 'Z')
                    || c == '_' || c == '-' || c == '.';
            if (!allowed) {
                throw new IllegalArgumentException(
                        "IPv6 zone ID contains an invalid character in server address: " + address);
            }
        }
        if (allDigits) {
            long value;
            try {
                value = Long.parseLong(zone);
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException(
                        "IPv6 numeric zone ID is out of range in server address: " + address, e);
            }
            if (value < 1 || value > Integer.MAX_VALUE) {
                throw new IllegalArgumentException(
                        "IPv6 numeric zone ID must be between 1 and "
                                + Integer.MAX_VALUE + " in server address: " + address);
            }
        }
    }
}
