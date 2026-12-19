package dev.viniciusith.syncer.client;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ServerHostParserTest {
    @Test
    void parsesBareHostnameAndIpv4() {
        assertEquals("example.com", ServerHostParser.parseHost("example.com"));
        assertEquals("192.168.1.10", ServerHostParser.parseHost("192.168.1.10"));
        assertEquals("localhost", ServerHostParser.parseHost("localhost"));
        assertEquals("my-server_1.example.net", ServerHostParser.parseHost("my-server_1.example.net"));
    }

    @Test
    void parsesHostWithPort() {
        assertEquals("example.com", ServerHostParser.parseHost("example.com:25565"));
        assertEquals("192.168.1.10", ServerHostParser.parseHost("192.168.1.10:1"));
        assertEquals("example.com", ServerHostParser.parseHost("example.com:65535"));
    }

    @Test
    void parsesBracketedIpv6() {
        assertEquals("::1", ServerHostParser.parseHost("[::1]"));
        assertEquals("::1", ServerHostParser.parseHost("[::1]:25565"));
        assertEquals("2001:db8::1", ServerHostParser.parseHost("[2001:db8::1]:25565"));
        assertEquals("2001:db8::1", ServerHostParser.parseHost("[2001:db8::1]"));
    }

    @Test
    void parsesUnbracketedIpv6() {
        assertEquals("::1", ServerHostParser.parseHost("::1"));
        assertEquals("2001:db8::1", ServerHostParser.parseHost("2001:db8::1"));
        assertEquals("fe80::1", ServerHostParser.parseHost("fe80::1"));
    }

    @Test
    void parsesScopedIpv6Literals() {
        assertEquals("fe80::1%4", ServerHostParser.parseHost("[fe80::1%4]:25565"));
        assertEquals("fe80::1%4", ServerHostParser.parseHost("[fe80::1%4]"));
        assertEquals("fe80::1%eth0", ServerHostParser.parseHost("[fe80::1%eth0]"));
        assertEquals("fe80::1%eth0", ServerHostParser.parseHost("[fe80::1%eth0]:25565"));
        assertEquals("fe80::1%4", ServerHostParser.parseHost("fe80::1%4"));
        assertEquals("fe80::1%eth0", ServerHostParser.parseHost("fe80::1%eth0"));
        assertEquals("fe80::1%enp8s0-1_2.3", ServerHostParser.parseHost("[fe80::1%enp8s0-1_2.3]:1"));
        assertEquals("fe80::1%2147483647", ServerHostParser.parseHost("fe80::1%2147483647"));
    }

    @Test
    void rejectsMalformedScopedIpv6Literals() {
        String longZone = "a".repeat(65);
        String[] invalid = {
                "[fe80::1%]",
                "fe80::1%",
                "[fe80::1%4%5]",
                "fe80::1%4%5",
                "[fe80::1% 4]",
                "[fe80::1%4 ]",
                "[fe80::1%4\n]",
                "[fe80::1%4\r]",
                "[fe80::1%4\t]",
                "[fe80::1%4/]",
                "[fe80::1%4\\]",
                "[fe80::1%4?]",
                "[fe80::1%4#]",
                "[fe80::1%0]",
                "[fe80::1%000]",
                "[fe80::1%2147483648]",
                "[fe80::1%99999999999999999999]",
                "[fe80::1%" + longZone + "]",
                "[%4]",
                "[fe80::1%4]:",
                "[fe80::1%4]:abc",
                "example.com%4"
        };
        for (String address : invalid) {
            assertThrows(IllegalArgumentException.class,
                    () -> ServerHostParser.parseHost(address),
                    "Expected rejection for: " + address);
        }
    }

    @Test
    void rejectsUnbracketedScopedIpv6WithPortWithClearMessage() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> ServerHostParser.parseHost("fe80::1%4:25565"));
        assertTrue(error.getMessage().contains("brackets"), "unexpected message: " + error.getMessage());
        assertThrows(IllegalArgumentException.class,
                () -> ServerHostParser.parseHost("fe80::1%eth0:25565"));
    }

    @Test
    void trimsSurroundingWhitespace() {
        assertEquals("example.com", ServerHostParser.parseHost("  example.com  "));
        assertEquals("::1", ServerHostParser.parseHost(" [::1]:25565 "));
    }

    @Test
    void rejectsMalformedAddresses() {
        String[] invalid = {
                null,
                "",
                "   ",
                "http://example.com",
                "example.com/path",
                "example.com?query",
                "user@example.com",
                "example.com:",
                ":25565",
                "example.com:abc",
                "example.com:0",
                "example.com:65536",
                "example.com:25565:1",
                "host name",
                "[::1",
                "::1]",
                "[]",
                "[]:25565",
                "[::1]:",
                "[::1]:abc",
                "[::1]:0",
                "[::1]extra",
                "[::1]:25565:1",
                ":::",
                "1::2::3",
                "[fffff::1]"
        };
        for (String address : invalid) {
            assertThrows(IllegalArgumentException.class,
                    () -> ServerHostParser.parseHost(address),
                    "Expected rejection for: " + address);
        }
    }
}
