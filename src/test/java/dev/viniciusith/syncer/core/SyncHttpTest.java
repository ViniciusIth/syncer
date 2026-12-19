package dev.viniciusith.syncer.core;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static dev.viniciusith.syncer.core.SyncTestFixtures.configEntry;
import static dev.viniciusith.syncer.core.SyncTestFixtures.manifest;
import static dev.viniciusith.syncer.core.SyncTestFixtures.modEntry;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SyncHttpTest {
    private static final Duration SHORT_TIMEOUT = Duration.ofSeconds(5);

    @Test
    void servesManifestAndFilesAndClientDownloadsEverything(@TempDir Path tempDir) throws Exception {
        Path serverDir = tempDir.resolve("server");
        byte[] jar = "jar-content-alpha".getBytes(StandardCharsets.UTF_8);
        byte[] config = "config-content".getBytes(StandardCharsets.UTF_8);
        Path jarPath = Files.createDirectories(serverDir.resolve("mods")).resolve("alpha.jar");
        Path configPath = Files.createDirectories(serverDir.resolve("config")).resolve("a.toml");
        Files.write(jarPath, jar);
        Files.write(configPath, config);

        SyncManifest manifest = manifest("server-1", "rev-1",
                List.of(modEntry("alpha.jar", "alpha", jar, false)),
                List.of(configEntry("a.toml", config)));
        ResolvedManifest resolved = new ResolvedManifest(manifest, Map.of(
                Hashing.sha256Hex(jar), jarPath.toAbsolutePath().normalize(),
                Hashing.sha256Hex(config), configPath.toAbsolutePath().normalize()));

        try (SyncHttpServer server = new SyncHttpServer("127.0.0.1", 0, () -> resolved)) {
            server.start();
            assertTrue(server.isRunning());
            int port = server.port();
            assertTrue(port > 0);
            server.start();
            assertEquals(port, server.port());

            String baseUrl = "http://127.0.0.1:" + port;
            try (HttpClient http = HttpClient.newBuilder()
                    .version(HttpClient.Version.HTTP_1_1)
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .connectTimeout(SHORT_TIMEOUT)
                    .build()) {
                byte[] manifestBytes = manifest.toJson().getBytes(StandardCharsets.UTF_8);
                HttpResponse<byte[]> manifestResponse = http.send(
                        HttpRequest.newBuilder(URI.create(baseUrl + SyncProtocol.MANIFEST_PATH))
                                .timeout(SHORT_TIMEOUT).GET().build(),
                        HttpResponse.BodyHandlers.ofByteArray());
                assertEquals(200, manifestResponse.statusCode());
                assertEquals("application/json",
                        manifestResponse.headers().firstValue("Content-Type").orElse(""));
                assertEquals("no-store",
                        manifestResponse.headers().firstValue("Cache-Control").orElse(""));
                assertEquals(String.valueOf(manifestBytes.length),
                        manifestResponse.headers().firstValue("Content-Length").orElse(""));
                assertArrayEquals(manifestBytes, manifestResponse.body());

                HttpResponse<byte[]> fileResponse = http.send(
                        HttpRequest.newBuilder(URI.create(baseUrl + SyncProtocol.FILE_PATH_PREFIX
                                        + Hashing.sha256Hex(jar)))
                                .timeout(SHORT_TIMEOUT).GET().build(),
                        HttpResponse.BodyHandlers.ofByteArray());
                assertEquals(200, fileResponse.statusCode());
                assertEquals("application/octet-stream",
                        fileResponse.headers().firstValue("Content-Type").orElse(""));
                assertEquals(String.valueOf(jar.length),
                        fileResponse.headers().firstValue("Content-Length").orElse(""));
                assertArrayEquals(jar, fileResponse.body());
            }

            Path downloads = tempDir.resolve("downloads");
            try (SyncHttpClient client = new SyncHttpClient("127.0.0.1", port,
                    SHORT_TIMEOUT, SHORT_TIMEOUT)) {
                assertEquals(manifest, client.fetchManifest());
                Path downloadedJar = downloads.resolve("nested/alpha.jar");
                client.download(Hashing.sha256Hex(jar), jar.length, downloadedJar);
                assertArrayEquals(jar, Files.readAllBytes(downloadedJar));

                Path downloadedConfig = downloads.resolve("a.toml");
                client.download(Hashing.sha256Hex(config), config.length, downloadedConfig);
                assertArrayEquals(config, Files.readAllBytes(downloadedConfig));
            }
        }
    }

    @Test
    void downloadRejectsUnknownShaAndChecksumMismatch(@TempDir Path tempDir) throws Exception {
        byte[] expected = "expected-content".getBytes(StandardCharsets.UTF_8);
        byte[] corrupted = expected.clone();
        corrupted[corrupted.length - 1] ^= 0x01;
        Path serverFile = Files.createDirectories(tempDir.resolve("server")).resolve("mod.jar");
        Files.write(serverFile, corrupted);
        String expectedSha = Hashing.sha256Hex(expected);

        SyncManifest manifest = manifest("server-1", "rev-1",
                List.of(modEntry("mod.jar", "mod", expected, false)), List.of());
        ResolvedManifest resolved = new ResolvedManifest(manifest,
                Map.of(expectedSha, serverFile.toAbsolutePath().normalize()));

        try (SyncHttpServer server = new SyncHttpServer("127.0.0.1", 0, () -> resolved)) {
            server.start();
            try (SyncHttpClient client = new SyncHttpClient("127.0.0.1", server.port(),
                    SHORT_TIMEOUT, SHORT_TIMEOUT)) {
                Path destination = tempDir.resolve("out/mod.jar");
                assertThrows(IOException.class,
                        () -> client.download(expectedSha, expected.length, destination));
                assertFalse(Files.exists(destination));

                String unknownSha = "0".repeat(64);
                Path unknownDest = tempDir.resolve("out/unknown.jar");
                assertThrows(IOException.class,
                        () -> client.download(unknownSha, 1, unknownDest));
                assertFalse(Files.exists(unknownDest));

                assertThrows(IllegalArgumentException.class,
                        () -> client.download("not-a-sha", 1, destination));
                assertThrows(IllegalArgumentException.class,
                        () -> client.download(expectedSha, -1, destination));
                assertThrows(IllegalArgumentException.class,
                        () -> client.download(expectedSha, SyncProtocol.MAX_MOD_JAR_BYTES + 1, destination));
            }
        }
    }

    @Test
    void rejectsInvalidRequestsAndUnknownResources(@TempDir Path tempDir) throws Exception {
        byte[] content = "abc".getBytes(StandardCharsets.UTF_8);
        byte[] unlisted = "unlisted".getBytes(StandardCharsets.UTF_8);
        Path file = Files.createDirectories(tempDir.resolve("server")).resolve("file.bin");
        Files.write(file, content);
        String sha = Hashing.sha256Hex(content);
        String unlistedSha = Hashing.sha256Hex(unlisted);
        SyncManifest manifest = manifest("server-1", "rev-1", List.of(), List.of(
                new ConfigEntry("file.bin", sha, content.length)));
        ResolvedManifest resolved = new ResolvedManifest(manifest,
                Map.of(sha, file.toAbsolutePath().normalize()));

        try (SyncHttpServer server = new SyncHttpServer("127.0.0.1", 0, () -> resolved)) {
            server.start();
            String baseUrl = "http://127.0.0.1:" + server.port();
            try (HttpClient http = HttpClient.newBuilder()
                    .version(HttpClient.Version.HTTP_1_1)
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .connectTimeout(SHORT_TIMEOUT)
                    .build()) {
                HttpResponse<String> post = http.send(
                        HttpRequest.newBuilder(URI.create(baseUrl + SyncProtocol.MANIFEST_PATH))
                                .timeout(SHORT_TIMEOUT)
                                .POST(HttpRequest.BodyPublishers.noBody()).build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(405, post.statusCode());
                assertEquals("GET", post.headers().firstValue("Allow").orElse(""));

                assertEquals(404, getStatus(http, baseUrl + "/syncer/v1/unknown"));
                assertEquals(404, getStatus(http, baseUrl + SyncProtocol.MANIFEST_PATH + "?x=1"));
                assertEquals(404, getStatus(http, baseUrl + "/syncer/v1/file/abc"));
                assertEquals(404, getStatus(http, baseUrl + "/syncer/v1/file/" + "a".repeat(64)));
                assertEquals(404, getStatus(http, baseUrl + "/syncer/v1/file/" + unlistedSha));
                assertEquals(404, getStatus(http,
                        baseUrl + "/syncer/v1/file/%2e%2e/manifest"));
                assertEquals(404, getStatus(http,
                        baseUrl + "/syncer/v1/file/" + sha + "/extra"));
            }
        }

        // Manifest sha present, but mapping missing -> 404.
        ResolvedManifest missingMapping = new ResolvedManifest(manifest, Map.of());
        try (SyncHttpServer server = new SyncHttpServer("127.0.0.1", 0, () -> missingMapping)) {
            server.start();
            try (HttpClient http = HttpClient.newBuilder()
                    .connectTimeout(SHORT_TIMEOUT)
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .build()) {
                assertEquals(404, getStatus(http,
                        "http://127.0.0.1:" + server.port() + SyncProtocol.FILE_PATH_PREFIX + sha));
            }
        }
    }

    @Test
    void supplierFailureReturns503AndCloseIsIdempotent(@TempDir Path tempDir) throws Exception {
        AtomicReference<ResolvedManifest> content = new AtomicReference<>();
        AtomicBoolean throwNow = new AtomicBoolean(false);
        try (SyncHttpServer server = new SyncHttpServer("127.0.0.1", 0, () -> {
            if (throwNow.get()) {
                throw new IllegalStateException("supplier failure");
            }
            return content.get();
        })) {
            server.start();
            String baseUrl = "http://127.0.0.1:" + server.port();
            try (HttpClient http = HttpClient.newBuilder()
                    .connectTimeout(SHORT_TIMEOUT)
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .build()) {
                assertEquals(503, getStatus(http, baseUrl + SyncProtocol.MANIFEST_PATH));
                throwNow.set(true);
                assertEquals(503, getStatus(http, baseUrl + SyncProtocol.MANIFEST_PATH));
                assertEquals(503, getStatus(http,
                        baseUrl + SyncProtocol.FILE_PATH_PREFIX + "a".repeat(64)));
            }
            server.close();
            assertFalse(server.isRunning());
            server.close();
        }
    }

    @Test
    void clientRejectsProtocolMismatch(@TempDir Path tempDir) throws Exception {
        HttpServer raw = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        raw.createContext(SyncProtocol.MANIFEST_PATH, exchange -> {
            byte[] body = ("{\"protocol\":2,\"serverId\":\"s\",\"revision\":\"r\","
                    + "\"mods\":[],\"configs\":[]}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
            exchange.close();
        });
        raw.start();
        try (SyncHttpClient client = new SyncHttpClient("127.0.0.1", raw.getAddress().getPort(),
                SHORT_TIMEOUT, SHORT_TIMEOUT)) {
            IOException error = assertThrows(IOException.class, client::fetchManifest);
            assertTrue(error.getMessage().toLowerCase().contains("protocol"),
                    "unexpected message: " + error.getMessage());
        } finally {
            raw.stop(0);
        }
    }

    @Test
    void bodyIdleTimeoutFailsStalledManifestAndDownload(@TempDir Path tempDir) throws Exception {
        Duration idleTimeout = Duration.ofMillis(250);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService serverExecutor = Executors.newFixedThreadPool(2, runnable -> {
            Thread thread = new Thread(runnable, "syncer-stall-test");
            thread.setDaemon(true);
            return thread;
        });
        HttpServer raw = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        raw.setExecutor(serverExecutor);
        raw.createContext("/", exchange -> {
            try {
                exchange.getResponseHeaders().set("Content-Type", "application/octet-stream");
                exchange.sendResponseHeaders(200, 1024);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.flush();
                    release.await(10, TimeUnit.SECONDS);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (IOException ignored) {
                // Client aborted the stalled exchange.
            } finally {
                exchange.close();
            }
        });
        raw.start();
        try (SyncHttpClient client = new SyncHttpClient("127.0.0.1", raw.getAddress().getPort(),
                SHORT_TIMEOUT, SHORT_TIMEOUT, idleTimeout)) {
            IOException manifestError = assertTimeoutPreemptively(Duration.ofSeconds(3),
                    () -> assertThrows(IOException.class, client::fetchManifest));
            assertTrue(manifestError.getMessage().toLowerCase().contains("timed out"),
                    "unexpected message: " + manifestError.getMessage());

            byte[] expected = new byte[1024];
            String sha = Hashing.sha256Hex(expected);
            Path destination = tempDir.resolve("out/stalled.jar");
            IOException downloadError = assertTimeoutPreemptively(Duration.ofSeconds(3),
                    () -> assertThrows(IOException.class,
                            () -> client.download(sha, expected.length, destination)));
            assertTrue(downloadError.getMessage().toLowerCase().contains("timed out"),
                    "unexpected message: " + downloadError.getMessage());
            assertFalse(Files.exists(destination));
        } finally {
            release.countDown();
            raw.stop(0);
            serverExecutor.shutdownNow();
        }
    }

    @Test
    void resolvedManifestValidatesPathsAndSharesShaMappings(@TempDir Path tempDir) throws Exception {
        byte[] shared = "shared".getBytes(StandardCharsets.UTF_8);
        Path file = tempDir.resolve("shared.bin");
        Files.write(file, shared);
        String sha = Hashing.sha256Hex(shared);
        SyncManifest manifest = manifest("server-1", "r1", List.of(
                modEntry("a.jar", "alpha", shared, false),
                modEntry("b.jar", "beta", shared, true)), List.of());

        ResolvedManifest resolved = new ResolvedManifest(manifest,
                Map.of(sha, file.toAbsolutePath().normalize()));
        assertEquals(file.toAbsolutePath().normalize(), resolved.filesBySha256().get(sha));
        assertThrows(UnsupportedOperationException.class,
                () -> resolved.filesBySha256().put("b".repeat(64), file));

        assertThrows(IllegalArgumentException.class,
                () -> new ResolvedManifest(manifest, Map.of(sha, Path.of("relative/file"))));
        assertThrows(IllegalArgumentException.class,
                () -> new ResolvedManifest(manifest, Map.of(sha, Path.of("/tmp/../etc/passwd"))));
        assertThrows(IllegalArgumentException.class,
                () -> new ResolvedManifest(manifest, Map.of("bad-sha", file)));
        assertThrows(IllegalArgumentException.class,
                () -> new ResolvedManifest(manifest, null));
    }

    @Test
    void clientValidatesHostAndPortAndFormatsIpv6() {
        assertThrows(IllegalArgumentException.class, () -> new SyncHttpClient(null, 80));
        assertThrows(IllegalArgumentException.class, () -> new SyncHttpClient("", 80));
        assertThrows(IllegalArgumentException.class, () -> new SyncHttpClient("http://localhost", 80));
        assertThrows(IllegalArgumentException.class, () -> new SyncHttpClient("localhost/path", 80));
        assertThrows(IllegalArgumentException.class, () -> new SyncHttpClient("bad host", 80));
        assertThrows(IllegalArgumentException.class, () -> new SyncHttpClient("localhost:8080", 80));
        assertThrows(IllegalArgumentException.class, () -> new SyncHttpClient(":::", 80));
        assertThrows(IllegalArgumentException.class, () -> new SyncHttpClient("localhost", 0));
        assertThrows(IllegalArgumentException.class, () -> new SyncHttpClient("localhost", 65536));
        assertThrows(IllegalArgumentException.class,
                () -> new SyncHttpClient("localhost", 80, Duration.ZERO, SHORT_TIMEOUT));
        assertThrows(IllegalArgumentException.class,
                () -> new SyncHttpClient("localhost", 80, SHORT_TIMEOUT, Duration.ZERO));
        assertThrows(IllegalArgumentException.class,
                () -> new SyncHttpClient("localhost", 80, SHORT_TIMEOUT, SHORT_TIMEOUT,
                        Duration.ZERO));
        assertThrows(IllegalArgumentException.class,
                () -> new SyncHttpClient("localhost", 80, SHORT_TIMEOUT, SHORT_TIMEOUT, null));

        assertDoesNotThrow(() -> {
            try (SyncHttpClient client = new SyncHttpClient("::1", 8080)) {
                assertTrue(client != null);
            }
        });
        assertDoesNotThrow(() -> {
            try (SyncHttpClient client = new SyncHttpClient("[::1]", 8080)) {
                assertTrue(client != null);
            }
        });
    }

    @Test
    void clientAcceptsScopedIpv6HostsAndRejectsBadZones() {
        assertDoesNotThrow(() -> {
            try (SyncHttpClient client = new SyncHttpClient("[fe80::1%4]", 8080)) {
                assertTrue(client != null);
            }
        });
        assertDoesNotThrow(() -> {
            try (SyncHttpClient client = new SyncHttpClient("fe80::1%4", 8080)) {
                assertTrue(client != null);
            }
        });
        assertDoesNotThrow(() -> {
            try (SyncHttpClient client = new SyncHttpClient("[fe80::1%eth0]", 8080)) {
                assertTrue(client != null);
            }
        });
        assertDoesNotThrow(() -> {
            try (SyncHttpClient client = new SyncHttpClient("[fe80::1%enp8s0-1_2.3]", 8080)) {
                assertTrue(client != null);
            }
        });
        assertDoesNotThrow(() -> {
            try (SyncHttpClient client = new SyncHttpClient("[fe80::1%2147483647]", 8080)) {
                assertTrue(client != null);
            }
        });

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
                "example.com%4",
                "[fe80::1%4]:25565"
        };
        for (String host : invalid) {
            assertThrows(IllegalArgumentException.class,
                    () -> new SyncHttpClient(host, 8080),
                    "Expected rejection for: " + host);
        }
    }

    @Test
    void formatsRfc6874UriForScopedIpv6() {
        assertEquals("http://[fe80::1%254]:8080",
                SyncHttpClient.formatBaseUrl("[fe80::1%4]", 8080));
        assertEquals("http://[fe80::1%25eth0]:8080",
                SyncHttpClient.formatBaseUrl("[fe80::1%eth0]", 8080));
        assertEquals("http://[fe80::1%25enp8s0-1]:8080",
                SyncHttpClient.formatBaseUrl("[fe80::1%enp8s0-1]", 8080));
        assertEquals("http://[::1]:8080", SyncHttpClient.formatBaseUrl("[::1]", 8080));
        assertEquals("http://127.0.0.1:8080", SyncHttpClient.formatBaseUrl("127.0.0.1", 8080));
        assertEquals("/syncer/v1/manifest",
                URI.create(SyncHttpClient.formatBaseUrl("[fe80::1%4]", 8080)
                        + SyncProtocol.MANIFEST_PATH).getRawPath());
    }

    @Test
    void scopedLinkLocalFetchDownloadAndHostHeaderWhenAvailable(@TempDir Path tempDir) throws Exception {
        byte[] jar = "link-local-jar".getBytes(StandardCharsets.UTF_8);
        SyncManifest manifest = manifest("server-1", "rev-1",
                List.of(modEntry("alpha.jar", "alpha", jar, false)), List.of());
        AtomicReference<String> manifestHost = new AtomicReference<>();
        AtomicReference<String> fileHost = new AtomicReference<>();
        HttpServer server = null;
        ScopedEndpoint selected = null;
        for (ScopedEndpoint endpoint : findLinkLocalEndpoints()) {
            try {
                InetAddress bindAddress = InetAddress.getByName(endpoint.address() + "%" + endpoint.index());
                server = startScopedTestServer(
                        bindAddress, manifest, jar, manifestHost, fileHost);
                selected = endpoint;
                break;
            } catch (IOException | RuntimeException ignored) {
                server = null;
            }
        }
        assumeTrue(server != null && selected != null,
                "No usable IPv6 link-local interface in this test environment");
        try {
            String host = "[" + selected.address() + "%" + selected.index() + "]";
            assertScopedFetchDownload(host, server.getAddress().getPort(),
                    manifest, jar, tempDir, manifestHost, fileHost);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void scopedIpv6LoopbackWithNumericZoneWhenAvailable(@TempDir Path tempDir) throws Exception {
        InetAddress loopback = InetAddress.getByName("::1");
        NetworkInterface loopbackInterface = NetworkInterface.getByInetAddress(loopback);
        assumeTrue(loopback instanceof Inet6Address && loopbackInterface != null,
                "No IPv6 loopback interface in this test environment");

        byte[] jar = "loopback-jar".getBytes(StandardCharsets.UTF_8);
        SyncManifest manifest = manifest("server-1", "rev-1",
                List.of(modEntry("alpha.jar", "alpha", jar, false)), List.of());
        AtomicReference<String> manifestHost = new AtomicReference<>();
        AtomicReference<String> fileHost = new AtomicReference<>();
        HttpServer server;
        try {
            server = startScopedTestServer(loopback, manifest, jar, manifestHost, fileHost);
        } catch (IOException e) {
            assumeTrue(false, "Cannot bind IPv6 loopback: " + e.getMessage());
            return;
        }
        try {
            String host = "[::1%" + loopbackInterface.getIndex() + "]";
            assertScopedFetchDownload(host, server.getAddress().getPort(),
                    manifest, jar, tempDir, manifestHost, fileHost);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void scopedRawChunkedResponseWithExtensionsAndTrailersDownloads(@TempDir Path tempDir) throws Exception {
        ScopedLoopback loopback = requireScopedLoopback();
        byte[] content = "chunked-body-content".getBytes(StandardCharsets.UTF_8);
        String text = new String(content, StandardCharsets.ISO_8859_1);
        String part0 = text.substring(0, 5);
        String part1 = text.substring(5, 12);
        String part2 = text.substring(12);
        String response = "HTTP/1.1 200 OK\r\n"
                + "Content-Type: application/octet-stream\r\n"
                + "Transfer-Encoding: chunked\r\n"
                + "Trailer: X-Checksum\r\n"
                + "\r\n"
                + Integer.toHexString(part0.length()) + ";ext=value\r\n" + part0 + "\r\n"
                + Integer.toHexString(part1.length()) + ";name=\"a;b\"\r\n" + part1 + "\r\n"
                + Integer.toHexString(part2.length()) + "\r\n" + part2 + "\r\n"
                + "0;last=yes\r\n"
                + "X-Checksum: abc123\r\n"
                + "X-Extra: one\r\n"
                + "\r\n";
        scopedDownloadSucceeds(loopback, respondRaw(response), content,
                tempDir.resolve("out/chunked.jar"), SHORT_TIMEOUT, SHORT_TIMEOUT, SHORT_TIMEOUT);
    }

    @Test
    void scopedRawChunkedTrailersAreBounded(@TempDir Path tempDir) throws Exception {
        ScopedLoopback loopback = requireScopedLoopback();
        byte[] content = "trailer-bounded".getBytes(StandardCharsets.UTF_8);
        String text = new String(content, StandardCharsets.ISO_8859_1);
        String chunkedHead = "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n"
                + Integer.toHexString(content.length) + "\r\n" + text + "\r\n0\r\n";

        StringBuilder tooManyLines = new StringBuilder(chunkedHead);
        for (int i = 0; i < 65; i++) {
            tooManyLines.append("X-Trailer-").append(i).append(": v\r\n");
        }
        tooManyLines.append("\r\n");

        StringBuilder tooManyBytes = new StringBuilder(chunkedHead);
        for (int i = 0; i < 3; i++) {
            tooManyBytes.append("X-Big: ").append("a".repeat(6000)).append("\r\n");
        }
        tooManyBytes.append("\r\n");

        IOException lineError = scopedDownloadExpectFailure(loopback,
                respondRaw(tooManyLines.toString()), content,
                tempDir.resolve("out/trailer-lines.jar"), SHORT_TIMEOUT, SHORT_TIMEOUT);
        assertTrue(lineError.getMessage().toLowerCase().contains("trailer"),
                "unexpected message: " + lineError.getMessage());

        IOException bytesError = scopedDownloadExpectFailure(loopback,
                respondRaw(tooManyBytes.toString()), content,
                tempDir.resolve("out/trailer-bytes.jar"), SHORT_TIMEOUT, SHORT_TIMEOUT);
        assertTrue(bytesError.getMessage().toLowerCase().contains("trailer"),
                "unexpected message: " + bytesError.getMessage());
    }

    @Test
    void scopedRawCloseDelimitedBodyDownloads(@TempDir Path tempDir) throws Exception {
        ScopedLoopback loopback = requireScopedLoopback();
        byte[] content = "close-delimited-body".getBytes(StandardCharsets.UTF_8);
        String response = "HTTP/1.1 200 OK\r\n"
                + "Content-Type: application/octet-stream\r\n"
                + "Connection: close\r\n"
                + "\r\n"
                + new String(content, StandardCharsets.ISO_8859_1);
        scopedDownloadSucceeds(loopback, respondRaw(response), content,
                tempDir.resolve("out/close-delimited.jar"), SHORT_TIMEOUT, SHORT_TIMEOUT, SHORT_TIMEOUT);
    }

    @Test
    void scopedRawHttp10SimpleResponseDownloads(@TempDir Path tempDir) throws Exception {
        ScopedLoopback loopback = requireScopedLoopback();
        byte[] content = "http10-body".getBytes(StandardCharsets.UTF_8);
        String response = "HTTP/1.0 200 OK\r\n"
                + "Content-Type: application/octet-stream\r\n"
                + "Content-Length: " + content.length + "\r\n"
                + "\r\n"
                + new String(content, StandardCharsets.ISO_8859_1);
        scopedDownloadSucceeds(loopback, respondRaw(response), content,
                tempDir.resolve("out/http10.jar"), SHORT_TIMEOUT, SHORT_TIMEOUT, SHORT_TIMEOUT);
    }

    @Test
    void scopedRawInterim100ContinueThen200Downloads(@TempDir Path tempDir) throws Exception {
        ScopedLoopback loopback = requireScopedLoopback();
        byte[] content = "after-continue".getBytes(StandardCharsets.UTF_8);
        String response = "HTTP/1.1 100 Continue\r\n\r\n"
                + "HTTP/1.1 103 Early Hints\r\nLink: </hint>; rel=preload\r\n\r\n"
                + "HTTP/1.1 200 OK\r\n"
                + "Content-Type: application/octet-stream\r\n"
                + "Content-Length: " + content.length + "\r\n"
                + "\r\n"
                + new String(content, StandardCharsets.ISO_8859_1);
        scopedDownloadSucceeds(loopback, respondRaw(response), content,
                tempDir.resolve("out/continue.jar"), SHORT_TIMEOUT, SHORT_TIMEOUT, SHORT_TIMEOUT);
    }

    @Test
    void scopedRawNon200FailsWithoutDestination(@TempDir Path tempDir) throws Exception {
        ScopedLoopback loopback = requireScopedLoopback();
        byte[] expected = "missing-body".getBytes(StandardCharsets.UTF_8);
        for (int status : new int[]{404, 500}) {
            String response = "HTTP/1.1 " + status + " Error\r\nContent-Length: 0\r\n\r\n";
            IOException error = scopedDownloadExpectFailure(loopback, respondRaw(response), expected,
                    tempDir.resolve("out/status-" + status + ".jar"), SHORT_TIMEOUT, SHORT_TIMEOUT);
            assertTrue(error.getMessage().contains(String.valueOf(status)),
                    "unexpected message: " + error.getMessage());
        }
    }

    @Test
    void scopedRawRedirectsAreNotFollowed(@TempDir Path tempDir) throws Exception {
        ScopedLoopback loopback = requireScopedLoopback();
        byte[] expected = "redirect-body".getBytes(StandardCharsets.UTF_8);
        for (int status : new int[]{301, 302}) {
            AtomicInteger requests = new AtomicInteger();
            RawHandler handler = socket -> {
                readRequestHead(socket);
                requests.incrementAndGet();
                writeRaw(socket, "HTTP/1.1 " + status + " Redirect\r\n"
                        + "Location: /elsewhere\r\nContent-Length: 0\r\n\r\n");
            };
            IOException error = scopedDownloadExpectFailure(loopback, handler, expected,
                    tempDir.resolve("out/redirect-" + status + ".jar"), SHORT_TIMEOUT, SHORT_TIMEOUT);
            assertTrue(error.getMessage().contains(String.valueOf(status)),
                    "unexpected message: " + error.getMessage());
            assertEquals(1, requests.get(), "redirect must not be followed");
        }
    }

    @Test
    void scopedRawFramingErrorsAreRejected(@TempDir Path tempDir) throws Exception {
        ScopedLoopback loopback = requireScopedLoopback();
        byte[] expected = "hello".getBytes(StandardCharsets.UTF_8);
        String ok = "HTTP/1.1 200 OK\r\n";
        String[] invalid = {
                ok + "Content-Length: 5\r\nContent-Length: 5\r\n\r\nhello",
                ok + "Content-Length: 5\r\nContent-Length: 6\r\n\r\nhello!",
                ok + "Content-Length: 5, 5\r\n\r\nhello",
                ok + "Content-Length: abc\r\n\r\nhello",
                ok + "Content-Length: +5\r\n\r\nhello",
                ok + "Content-Length: -5\r\n\r\nhello",
                ok + "Content-Length: \r\n\r\nhello",
                ok + "Transfer-Encoding: gzip\r\n\r\nhello",
                ok + "Transfer-Encoding: gzip, chunked\r\n\r\n5\r\nhello\r\n0\r\n\r\n",
                ok + "Transfer-Encoding: chunked, gzip\r\n\r\n5\r\nhello\r\n0\r\n\r\n",
                ok + "Transfer-Encoding: chunked, chunked\r\n\r\n5\r\nhello\r\n0\r\n\r\n",
                ok + "Transfer-Encoding: \r\n\r\nhello"
        };
        for (int i = 0; i < invalid.length; i++) {
            scopedDownloadExpectFailure(loopback, respondRaw(invalid[i]), expected,
                    tempDir.resolve("out/framing-" + i + ".jar"), SHORT_TIMEOUT, SHORT_TIMEOUT);
        }
    }

    @Test
    void scopedRawChunkedTakesPrecedenceOverContentLength(@TempDir Path tempDir) throws Exception {
        ScopedLoopback loopback = requireScopedLoopback();
        byte[] content = "chunked-wins".getBytes(StandardCharsets.UTF_8);
        String response = "HTTP/1.1 200 OK\r\n"
                + "Transfer-Encoding: chunked\r\n"
                + "Content-Length: 9999\r\n"
                + "Content-Length: not-a-number\r\n"
                + "\r\n"
                + Integer.toHexString(content.length) + "\r\n"
                + new String(content, StandardCharsets.ISO_8859_1) + "\r\n"
                + "0\r\n\r\n";
        scopedDownloadSucceeds(loopback, respondRaw(response), content,
                tempDir.resolve("out/chunked-precedence.jar"),
                SHORT_TIMEOUT, SHORT_TIMEOUT, SHORT_TIMEOUT);
    }

    @Test
    void scopedRawHeaderBoundsAndMalformedHeadersRejected(@TempDir Path tempDir) throws Exception {
        ScopedLoopback loopback = requireScopedLoopback();
        byte[] expected = "header-body".getBytes(StandardCharsets.UTF_8);
        StringBuilder tooManyHeaders = new StringBuilder("HTTP/1.1 200 OK\r\n");
        for (int i = 0; i < 257; i++) {
            tooManyHeaders.append("X-Header-").append(i).append(": v\r\n");
        }
        tooManyHeaders.append("\r\n");

        String[][] cases = {
                {"HTTP/1.1 200 OK\r\nX-Long: " + "a".repeat(8200) + "\r\n\r\n", "too long"},
                {tooManyHeaders.toString(), "too many"},
                {"HTTP/1.1 200 OK\r\nMalformedHeader\r\n\r\n", "malformed"},
                {"NOT-HTTP\r\n\r\n", "status"}
        };
        for (int i = 0; i < cases.length; i++) {
            IOException error = scopedDownloadExpectFailure(loopback, respondRaw(cases[i][0]), expected,
                    tempDir.resolve("out/headers-" + i + ".jar"), SHORT_TIMEOUT, SHORT_TIMEOUT);
            assertTrue(error.getMessage().toLowerCase().contains(cases[i][1]),
                    "unexpected message: " + error.getMessage());
        }
    }

    @Test
    void scopedRawStalledBodyFailsViaReadIdleTimeout(@TempDir Path tempDir) throws Exception {
        ScopedLoopback loopback = requireScopedLoopback();
        byte[] expected = "stalled-body".getBytes(StandardCharsets.UTF_8);
        Path destination = tempDir.resolve("out/stalled-scoped.jar");
        long startNanos = System.nanoTime();
        IOException error = scopedDownloadExpectFailure(loopback, socket -> {
            readRequestHead(socket);
            writeRaw(socket, "HTTP/1.1 200 OK\r\n"
                    + "Content-Type: application/octet-stream\r\n"
                    + "Content-Length: " + expected.length + "\r\n\r\n");
            socket.getInputStream().read();
        }, expected, destination, Duration.ofMillis(250), Duration.ofMillis(900));
        long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        String message = error.getMessage().toLowerCase();
        assertTrue(message.contains("timed out"), "unexpected message: " + error.getMessage());
        assertTrue(message.contains("body"), "expected body idle timeout, got: " + error.getMessage());
        assertTrue(elapsedMillis >= 500,
                "stalled body failed before read-idle timeout: " + elapsedMillis + " ms");
    }

    @Test
    void scopedRawSlowProgressingBodySurvivesShortRequestTimeout(@TempDir Path tempDir) throws Exception {
        ScopedLoopback loopback = requireScopedLoopback();
        byte[] content = "slow-progressing-body-payload".getBytes(StandardCharsets.UTF_8);
        Path destination = tempDir.resolve("out/slow-scoped.jar");
        RawHandler handler = socket -> {
            readRequestHead(socket);
            writeRaw(socket, "HTTP/1.1 200 OK\r\n"
                    + "Content-Type: application/octet-stream\r\n"
                    + "Content-Length: " + content.length + "\r\n\r\n");
            int chunkSize = Math.max(1, content.length / 8);
            int offset = 0;
            while (offset < content.length) {
                int length = Math.min(chunkSize, content.length - offset);
                writeRaw(socket, content, offset, length);
                offset += length;
                if (offset < content.length) {
                    Thread.sleep(120);
                }
            }
        };
        scopedDownloadSucceeds(loopback, handler, content, destination,
                SHORT_TIMEOUT, Duration.ofMillis(400), Duration.ofSeconds(2));
    }

    @Test
    void scopedRawAbortAndCloseDuringBodyReadFailPromptlyAndCleanUp(@TempDir Path tempDir) throws Exception {
        ScopedLoopback loopback = requireScopedLoopback();
        byte[] expected = new byte[4096];
        for (int i = 0; i < expected.length; i++) {
            expected[i] = (byte) i;
        }
        String sha = Hashing.sha256Hex(expected);
        for (boolean useAbort : new boolean[]{true, false}) {
            CountDownLatch bodySent = new CountDownLatch(1);
            Path destination = tempDir.resolve("out/abort-" + useAbort + ".jar");
            RawHandler handler = socket -> {
                readRequestHead(socket);
                writeRaw(socket, "HTTP/1.1 200 OK\r\n"
                        + "Content-Type: application/octet-stream\r\n"
                        + "Content-Length: " + expected.length + "\r\n\r\n");
                writeRaw(socket, expected, 0, 16);
                bodySent.countDown();
                socket.getInputStream().read();
            };
            try (RawScopedServer server = startRawServer(loopback, handler);
                 SyncHttpClient client = new SyncHttpClient(loopback.host(), server.port(),
                         SHORT_TIMEOUT, SHORT_TIMEOUT)) {
                ExecutorService caller = Executors.newSingleThreadExecutor(runnable -> {
                    Thread thread = new Thread(runnable, "syncer-abort-test-client");
                    thread.setDaemon(true);
                    return thread;
                });
                try {
                    Future<IOException> future = caller.submit(() -> {
                        try {
                            client.download(sha, expected.length, destination);
                            return null;
                        } catch (IOException e) {
                            return e;
                        }
                    });
                    assertTrue(bodySent.await(3, TimeUnit.SECONDS), "server did not send body prefix");
                    long waitDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                    while (!Files.exists(destination) && System.nanoTime() < waitDeadline) {
                        Thread.sleep(10);
                    }
                    assertTrue(Files.exists(destination), "destination not created before abort");
                    if (useAbort) {
                        client.abort();
                    } else {
                        client.close();
                    }
                    IOException failure = future.get(3, TimeUnit.SECONDS);
                    assertTrue(failure != null, "download should fail after abort or close");
                    assertTrue(failure.getMessage().toLowerCase().contains("cancel"),
                            "unexpected message: " + failure.getMessage());
                    assertFalse(Files.exists(destination));
                } finally {
                    caller.shutdownNow();
                }
            }
        }
    }

    @Test
    void scopedRawChecksumAndSizeMismatchCleanUpDestination(@TempDir Path tempDir) throws Exception {
        ScopedLoopback loopback = requireScopedLoopback();
        byte[] expected = "expected-body".getBytes(StandardCharsets.UTF_8);
        byte[] corrupted = expected.clone();
        corrupted[corrupted.length - 1] ^= 0x01;
        String shaResponse = "HTTP/1.1 200 OK\r\n"
                + "Content-Type: application/octet-stream\r\n"
                + "Content-Length: " + corrupted.length + "\r\n\r\n"
                + new String(corrupted, StandardCharsets.ISO_8859_1);
        IOException shaError = scopedDownloadExpectFailure(loopback, respondRaw(shaResponse), expected,
                tempDir.resolve("out/sha-mismatch.jar"), SHORT_TIMEOUT, SHORT_TIMEOUT);
        assertTrue(shaError.getMessage().toLowerCase().contains("sha-256"),
                "unexpected message: " + shaError.getMessage());

        byte[] oversized = "expected-body-extra".getBytes(StandardCharsets.UTF_8);
        String sizeResponse = "HTTP/1.1 200 OK\r\nConnection: close\r\n\r\n"
                + new String(oversized, StandardCharsets.ISO_8859_1);
        IOException sizeError = scopedDownloadExpectFailure(loopback, respondRaw(sizeResponse), expected,
                tempDir.resolve("out/size-mismatch.jar"), SHORT_TIMEOUT, SHORT_TIMEOUT);
        assertTrue(sizeError.getMessage().toLowerCase().contains("exceeds"),
                "unexpected message: " + sizeError.getMessage());
    }

    @Test
    void scopedHyphenatedZoneConstructsAndFailsWithIoException() throws Exception {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getByName("::1"))) {
            closedPort = socket.getLocalPort();
        } catch (IOException e) {
            try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
                closedPort = socket.getLocalPort();
            }
        }
        int port = closedPort;
        Duration timeout = Duration.ofMillis(300);
        assertDoesNotThrow(() -> {
            try (SyncHttpClient client =
                         new SyncHttpClient("::1%enp8s0-1", port, timeout, timeout, timeout)) {
                IOException error = assertTimeoutPreemptively(Duration.ofSeconds(5),
                        () -> assertThrows(IOException.class, client::fetchManifest));
                assertTrue(error.getMessage().contains("scoped IPv6 host"),
                        "unexpected message: " + error.getMessage());
            }
        });
    }

    @Test
    void scopedRawResolutionErrorIncludesFullScopedAddress() {
        String host = "[fe80::1%syncer_missing_iface]";
        try (SyncHttpClient client = new SyncHttpClient(host, 8080, SHORT_TIMEOUT, SHORT_TIMEOUT)) {
            IOException error = assertThrows(IOException.class, client::fetchManifest);
            assertTrue(error.getMessage().contains("fe80::1%syncer_missing_iface"),
                    "unexpected message: " + error.getMessage());
        }
    }

    @Test
    void scopedIpv6LoopbackWithNamedZoneWhenAvailable(@TempDir Path tempDir) throws Exception {
        ScopedLoopback loopback = requireScopedLoopback();
        String interfaceName = loopback.networkInterface().getName();
        assumeTrue(interfaceName.matches("[A-Za-z0-9_.]+"),
                "Interface name is not usable as a named IPv6 zone in this test: " + interfaceName);
        boolean resolves;
        try {
            resolves = InetAddress.getByName("::1%" + interfaceName) instanceof Inet6Address;
        } catch (UnknownHostException e) {
            resolves = false;
        }
        assumeTrue(resolves, "Named IPv6 zone resolution unavailable for interface " + interfaceName);

        byte[] content = "named-zone-jar".getBytes(StandardCharsets.UTF_8);
        String response = "HTTP/1.1 200 OK\r\n"
                + "Content-Type: application/octet-stream\r\n"
                + "Content-Length: " + content.length + "\r\n\r\n"
                + new String(content, StandardCharsets.ISO_8859_1);
        String sha = Hashing.sha256Hex(content);
        Path destination = tempDir.resolve("out/named-zone.jar");
        try (RawScopedServer server = startRawServer(loopback, respondRaw(response));
             SyncHttpClient client = new SyncHttpClient(loopback.namedHost(), server.port(),
                     SHORT_TIMEOUT, SHORT_TIMEOUT)) {
            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
                client.download(sha, content.length, destination);
                return null;
            });
        }
        assertArrayEquals(content, Files.readAllBytes(destination));
    }

    private static void assertScopedFetchDownload(String host, int port, SyncManifest manifest, byte[] jar,
                                                  Path tempDir, AtomicReference<String> manifestHost,
                                                  AtomicReference<String> fileHost) throws Exception {
        String sha = Hashing.sha256Hex(jar);
        Path destination = tempDir.resolve("out/alpha.jar");
        try (SyncHttpClient client = new SyncHttpClient(host, port, SHORT_TIMEOUT, SHORT_TIMEOUT)) {
            SyncManifest fetched = assertTimeoutPreemptively(Duration.ofSeconds(10),
                    client::fetchManifest);
            assertEquals(manifest, fetched);
            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
                client.download(sha, jar.length, destination);
                return null;
            });
        }
        assertArrayEquals(jar, Files.readAllBytes(destination));
        String expectedHost = "[" + host.substring(1, host.indexOf('%')) + "]:" + port;
        assertEquals(expectedHost, manifestHost.get());
        assertEquals(expectedHost, fileHost.get());
        assertFalse(manifestHost.get().contains("%"));
        assertFalse(fileHost.get().contains("%"));
    }

    private static HttpServer startScopedTestServer(InetAddress bindAddress, SyncManifest manifest, byte[] jar,
                                                    AtomicReference<String> manifestHost,
                                                    AtomicReference<String> fileHost) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(bindAddress, 0), 0);
        String sha = Hashing.sha256Hex(jar);
        server.createContext(SyncProtocol.MANIFEST_PATH, exchange -> {
            manifestHost.set(exchange.getRequestHeaders().getFirst("Host"));
            byte[] body = manifest.toJson().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
            exchange.close();
        });
        server.createContext(SyncProtocol.FILE_PATH_PREFIX + sha, exchange -> {
            fileHost.set(exchange.getRequestHeaders().getFirst("Host"));
            exchange.getResponseHeaders().set("Content-Type", "application/octet-stream");
            exchange.sendResponseHeaders(200, jar.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(jar);
            }
            exchange.close();
        });
        try {
            server.start();
        } catch (RuntimeException e) {
            server.stop(0);
            throw new IOException("Failed to start scoped test server", e);
        }
        return server;
    }

    private static List<ScopedEndpoint> findLinkLocalEndpoints() {
        List<ScopedEndpoint> endpoints = new ArrayList<>();
        try {
            for (NetworkInterface networkInterface : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!networkInterface.isUp()) {
                    continue;
                }
                int index = networkInterface.getIndex();
                for (InetAddress address : Collections.list(networkInterface.getInetAddresses())) {
                    if (!(address instanceof Inet6Address) || !address.isLinkLocalAddress()) {
                        continue;
                    }
                    String raw = address.getHostAddress();
                    int percent = raw.indexOf('%');
                    String plain = percent >= 0 ? raw.substring(0, percent) : raw;
                    endpoints.add(new ScopedEndpoint(plain, networkInterface.getName(), index));
                }
            }
        } catch (SocketException ignored) {
            // No interfaces available in this environment.
        }
        return endpoints;
    }

    private record ScopedEndpoint(String address, String interfaceName, int index) {
    }

    private record ScopedLoopback(InetAddress bindAddress, NetworkInterface networkInterface) {
        private String host() {
            return "[::1%" + networkInterface.getIndex() + "]";
        }

        private String namedHost() {
            return "[::1%" + networkInterface.getName() + "]";
        }
    }

    private static ScopedLoopback requireScopedLoopback() {
        InetAddress loopback;
        NetworkInterface networkInterface;
        try {
            loopback = InetAddress.getByName("::1");
            networkInterface = NetworkInterface.getByInetAddress(loopback);
        } catch (UnknownHostException | SocketException e) {
            assumeTrue(false, "No IPv6 loopback interface in this test environment: " + e.getMessage());
            return null;
        }
        assumeTrue(loopback instanceof Inet6Address && networkInterface != null,
                "No IPv6 loopback interface in this test environment");
        return new ScopedLoopback(loopback, networkInterface);
    }

    private static void scopedDownloadSucceeds(ScopedLoopback loopback, RawHandler handler,
                                               byte[] content, Path destination,
                                               Duration connectTimeout, Duration requestTimeout,
                                               Duration readIdleTimeout) throws Exception {
        String sha = Hashing.sha256Hex(content);
        try (RawScopedServer server = startRawServer(loopback, handler);
             SyncHttpClient client = new SyncHttpClient(loopback.host(), server.port(),
                     connectTimeout, requestTimeout, readIdleTimeout)) {
            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
                client.download(sha, content.length, destination);
                return null;
            });
        }
        assertArrayEquals(content, Files.readAllBytes(destination));
    }

    private static IOException scopedDownloadExpectFailure(ScopedLoopback loopback, RawHandler handler,
                                                           byte[] expected, Path destination,
                                                           Duration requestTimeout,
                                                           Duration readIdleTimeout) throws Exception {
        String sha = Hashing.sha256Hex(expected);
        try (RawScopedServer server = startRawServer(loopback, handler);
             SyncHttpClient client = new SyncHttpClient(loopback.host(), server.port(),
                     SHORT_TIMEOUT, requestTimeout, readIdleTimeout)) {
            IOException error = assertTimeoutPreemptively(Duration.ofSeconds(5),
                    () -> assertThrows(IOException.class,
                            () -> client.download(sha, expected.length, destination)));
            assertFalse(Files.exists(destination));
            return error;
        }
    }

    private static RawHandler respondRaw(String response) {
        return socket -> {
            readRequestHead(socket);
            writeRaw(socket, response);
        };
    }

    private static RawScopedServer startRawServer(ScopedLoopback loopback, RawHandler handler) {
        try {
            return new RawScopedServer(loopback.bindAddress(), handler);
        } catch (IOException e) {
            assumeTrue(false, "Cannot bind IPv6 loopback raw server: " + e.getMessage());
            return null;
        }
    }

    @FunctionalInterface
    private interface RawHandler {
        void handle(Socket socket) throws Exception;
    }

    private static final class RawScopedServer implements AutoCloseable {
        private final ServerSocket serverSocket;
        private final ExecutorService executor;
        private final Set<Socket> sockets = ConcurrentHashMap.newKeySet();

        private RawScopedServer(InetAddress bindAddress, RawHandler handler) throws IOException {
            ServerSocket socket = new ServerSocket();
            try {
                socket.bind(new InetSocketAddress(bindAddress, 0));
            } catch (IOException e) {
                closeRawQuietly(socket);
                throw e;
            }
            this.serverSocket = socket;
            this.executor = Executors.newCachedThreadPool(runnable -> {
                Thread thread = new Thread(runnable, "syncer-scoped-raw-server");
                thread.setDaemon(true);
                return thread;
            });
            executor.submit(() -> {
                while (!serverSocket.isClosed()) {
                    try {
                        Socket client = serverSocket.accept();
                        sockets.add(client);
                        executor.submit(() -> {
                            try (Socket ignored = client) {
                                handler.handle(client);
                            } catch (Exception ignored) {
                                // Client closed or server shut down.
                            } finally {
                                sockets.remove(client);
                            }
                        });
                    } catch (IOException e) {
                        break;
                    }
                }
            });
        }

        private int port() {
            return serverSocket.getLocalPort();
        }

        @Override
        public void close() {
            closeRawQuietly(serverSocket);
            for (Socket socket : sockets) {
                closeRawQuietly(socket);
            }
            executor.shutdownNow();
        }
    }

    private static String readRequestHead(Socket socket) throws IOException {
        InputStream in = socket.getInputStream();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) != -1) {
            out.write(b);
            if (out.size() >= 4) {
                byte[] bytes = out.toByteArray();
                int n = bytes.length;
                if (bytes[n - 4] == '\r' && bytes[n - 3] == '\n'
                        && bytes[n - 2] == '\r' && bytes[n - 1] == '\n') {
                    break;
                }
            }
            if (out.size() > 32768) {
                throw new IOException("Request head is too large");
            }
        }
        return out.toString(StandardCharsets.ISO_8859_1);
    }

    private static void writeRaw(Socket socket, String text) throws IOException {
        writeRaw(socket, text.getBytes(StandardCharsets.ISO_8859_1));
    }

    private static void writeRaw(Socket socket, byte[] data) throws IOException {
        OutputStream out = socket.getOutputStream();
        out.write(data);
        out.flush();
    }

    private static void writeRaw(Socket socket, byte[] data, int offset, int length) throws IOException {
        OutputStream out = socket.getOutputStream();
        out.write(data, offset, length);
        out.flush();
    }

    private static void closeRawQuietly(AutoCloseable closeable) {
        try {
            closeable.close();
        } catch (Throwable ignored) {
            // Best-effort cleanup.
        }
    }

    private static int getStatus(HttpClient http, String url) throws Exception {
        HttpResponse<String> response = http.send(
                HttpRequest.newBuilder(URI.create(url))
                        .timeout(SHORT_TIMEOUT).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        return response.statusCode();
    }
}
