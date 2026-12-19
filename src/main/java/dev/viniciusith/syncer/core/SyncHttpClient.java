package dev.viniciusith.syncer.core;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import javax.net.ssl.SSLSession;

/**
 * Small HTTP client for the Syncer manifest and file endpoints. Redirects are
 * never followed; connect, request and response-body read idle timeouts bound
 * every call, and {@link #abort()} cancels an active response body promptly.
 */
public final class SyncHttpClient implements AutoCloseable {
    private static final Duration DEFAULT_CONNECT_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration DEFAULT_REQUEST_TIMEOUT = Duration.ofSeconds(30);
    private static final Duration DEFAULT_READ_IDLE_TIMEOUT = Duration.ofSeconds(30);
    private static final int MAX_ZONE_LENGTH = 64;
    private static final int MAX_RESPONSE_HEADER_LINE = 8192;
    private static final int MAX_RESPONSE_HEADERS = 256;
    private static final int MAX_TRAILER_LINES = 64;
    private static final long MAX_TRAILER_BYTES = 16 * 1024;
    private static final ScheduledExecutorService IDLE_WATCHDOG = createIdleWatchdog();

    private final String baseUrl;
    private final int port;
    private final String scopedAddress;
    private final String hostHeader;
    private final Duration connectTimeout;
    private final Duration requestTimeout;
    private final Duration readIdleTimeout;
    private final HttpClient client;
    private final Object stateLock = new Object();
    private final Set<WatchdogInputStream> activeBodies =
            Collections.newSetFromMap(new IdentityHashMap<>());
    private final Set<Socket> activeSockets = Collections.newSetFromMap(new IdentityHashMap<>());
    private boolean closed;

    public SyncHttpClient(String host, int port) {
        this(host, port, DEFAULT_CONNECT_TIMEOUT, DEFAULT_REQUEST_TIMEOUT);
    }

    public SyncHttpClient(String host, int port, Duration connectTimeout, Duration requestTimeout) {
        this(host, port, connectTimeout, requestTimeout, DEFAULT_READ_IDLE_TIMEOUT);
    }

    public SyncHttpClient(String host, int port, Duration connectTimeout, Duration requestTimeout,
                          Duration readIdleTimeout) {
        String formattedHost = normalizeHost(host);
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("port must be between 1 and 65535: " + port);
        }
        if (connectTimeout == null || connectTimeout.isZero() || connectTimeout.isNegative()) {
            throw new IllegalArgumentException("connectTimeout must be positive");
        }
        if (requestTimeout == null || requestTimeout.isZero() || requestTimeout.isNegative()) {
            throw new IllegalArgumentException("requestTimeout must be positive");
        }
        if (readIdleTimeout == null || readIdleTimeout.isZero() || readIdleTimeout.isNegative()) {
            throw new IllegalArgumentException("readIdleTimeout must be positive");
        }
        this.port = port;
        this.connectTimeout = connectTimeout;
        this.requestTimeout = requestTimeout;
        this.readIdleTimeout = readIdleTimeout;
        int percent = formattedHost.indexOf('%');
        if (percent >= 0) {
            String scoped = formattedHost.substring(1, formattedHost.length() - 1);
            int zoneStart = scoped.indexOf('%');
            String unscoped = scoped.substring(0, zoneStart);
            this.scopedAddress = scoped;
            this.hostHeader = "[" + unscoped + "]:" + port;
        } else {
            this.scopedAddress = null;
            this.hostHeader = formattedHost + ":" + port;
        }
        this.baseUrl = formatBaseUrl(formattedHost, port);
        this.client = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(connectTimeout)
                .build();
    }

    static String formatBaseUrl(String normalizedHost, int port) {
        int zoneStart = normalizedHost.indexOf('%');
        String host = zoneStart < 0
                ? normalizedHost
                : normalizedHost.substring(0, zoneStart) + "%25" + normalizedHost.substring(zoneStart + 1);
        return "http://" + host + ":" + port;
    }

    private static ScheduledExecutorService createIdleWatchdog() {
        ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1, runnable -> {
            Thread thread = new Thread(runnable, "syncer-http-idle-watchdog");
            thread.setDaemon(true);
            return thread;
        });
        executor.setRemoveOnCancelPolicy(true);
        return executor;
    }

    public SyncManifest fetchManifest() throws IOException {
        HttpResponse<InputStream> response = sendGet(SyncProtocol.MANIFEST_PATH, "application/json");
        try (InputStream body = managedBody(response.body())) {
            int status = response.statusCode();
            if (status != 200) {
                throw new IOException("Manifest request failed with HTTP status " + status);
            }
            if (body == null) {
                throw new IOException("Manifest response had no body");
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            long total = 0;
            int read;
            while ((read = body.read(buffer)) != -1) {
                if (read == 0) {
                    continue;
                }
                total += read;
                if (total > SyncProtocol.MAX_MANIFEST_BYTES) {
                    throw new IOException(
                            "Manifest exceeds maximum size of " + SyncProtocol.MAX_MANIFEST_BYTES + " bytes");
                }
                out.write(buffer, 0, read);
            }
            String json = out.toString(StandardCharsets.UTF_8);
            SyncManifest manifest;
            try {
                manifest = SyncManifest.fromJson(json);
            } catch (IllegalArgumentException e) {
                throw new IOException("Invalid manifest: " + e.getMessage(), e);
            }
            if (manifest.protocol() != SyncProtocol.PROTOCOL_VERSION) {
                throw new IOException("Unsupported manifest protocol version: " + manifest.protocol()
                        + " (expected " + SyncProtocol.PROTOCOL_VERSION + ")");
            }
            return manifest;
        }
    }

    public void download(String sha256, long expectedSize, Path destination) throws IOException {
        Validation.requireSha256(sha256, "sha256");
        Validation.requireSize(expectedSize, SyncProtocol.MAX_MOD_JAR_BYTES, "expectedSize");
        if (destination == null) {
            throw new IllegalArgumentException("destination must not be null");
        }
        HttpResponse<InputStream> response = sendGet(
                SyncProtocol.FILE_PATH_PREFIX + sha256, "application/octet-stream");
        try (InputStream body = managedBody(response.body())) {
            int status = response.statusCode();
            if (status != 200) {
                throw new IOException("File download failed for " + sha256 + " with HTTP status " + status);
            }
            Optional<String> contentLength = response.headers().firstValue("Content-Length");
            if (contentLength.isPresent()) {
                long declared;
                try {
                    declared = Long.parseLong(contentLength.get().trim());
                } catch (NumberFormatException e) {
                    throw new IOException("Invalid Content-Length header: " + contentLength.get(), e);
                }
                if (declared != expectedSize) {
                    throw new IOException("Content-Length mismatch for " + sha256 + ": expected "
                            + expectedSize + " but server sent " + declared);
                }
            }
            if (body == null) {
                throw new IOException("File response had no body for " + sha256);
            }
            Path parent = destination.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            MessageDigest digest = newSha256();
            long total = 0;
            byte[] buffer = new byte[64 * 1024];
            try (OutputStream out = Files.newOutputStream(destination,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
                int read;
                while ((read = body.read(buffer)) != -1) {
                    if (read == 0) {
                        continue;
                    }
                    total += read;
                    if (total > expectedSize) {
                        throw new IOException("Downloaded file exceeds expected size of "
                                + expectedSize + " bytes for " + sha256);
                    }
                    digest.update(buffer, 0, read);
                    out.write(buffer, 0, read);
                }
            }
            if (total != expectedSize) {
                throw new IOException("Downloaded " + total + " bytes but expected "
                        + expectedSize + " for " + sha256);
            }
            String actualSha = HexFormat.of().formatHex(digest.digest());
            if (!actualSha.equals(sha256)) {
                throw new IOException("SHA-256 mismatch for downloaded file: expected "
                        + sha256 + " but got " + actualSha);
            }
        } catch (IOException | RuntimeException e) {
            try {
                Files.deleteIfExists(destination);
            } catch (IOException deleteFailure) {
                e.addSuppressed(deleteFailure);
            }
            if (e instanceof IOException io) {
                throw io;
            }
            throw new IOException("Failed to download " + sha256, e);
        }
    }

    /**
     * Cancels the active request/body promptly. Subsequent calls fail and
     * further calls to {@link #close()} are safe no-ops.
     */
    public void abort() {
        shutdown(true);
    }

    @Override
    public void close() {
        shutdown(false);
    }

    private void shutdown(boolean immediate) {
        List<WatchdogInputStream> bodiesToClose;
        List<Socket> socketsToClose;
        synchronized (stateLock) {
            if (closed) {
                return;
            }
            closed = true;
            bodiesToClose = new ArrayList<>(activeBodies);
            activeBodies.clear();
            socketsToClose = new ArrayList<>(activeSockets);
            activeSockets.clear();
        }
        for (WatchdogInputStream body : bodiesToClose) {
            closeQuietly(body);
        }
        for (Socket socket : socketsToClose) {
            closeQuietly(socket);
        }
        if (immediate) {
            try {
                client.shutdownNow();
            } catch (Throwable ignored) {
                // Best-effort cancellation.
            }
        } else {
            try {
                client.close();
            } catch (Throwable ignored) {
                // Best-effort cleanup.
            }
        }
    }

    private boolean isClosed() {
        synchronized (stateLock) {
            return closed;
        }
    }

    private InputStream managedBody(InputStream rawBody) throws IOException {
        if (rawBody == null) {
            return null;
        }
        WatchdogInputStream body = new WatchdogInputStream(rawBody);
        synchronized (stateLock) {
            if (closed) {
                closeQuietly(rawBody);
                throw new IOException("SyncHttpClient is closed");
            }
            activeBodies.add(body);
        }
        body.startWatchdog();
        return body;
    }

    private static void closeQuietly(AutoCloseable closeable) {
        try {
            closeable.close();
        } catch (Throwable ignored) {
            // Best-effort cleanup.
        }
    }

    private HttpResponse<InputStream> sendGet(String path, String accept) throws IOException {
        if (isClosed()) {
            throw new IOException("SyncHttpClient is closed");
        }
        if (scopedAddress != null) {
            return sendScopedGet(path, accept);
        }
        HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .GET()
                .timeout(requestTimeout)
                .header("Accept", accept)
                .build();
        try {
            return client.send(request, HttpResponse.BodyHandlers.ofInputStream());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("HTTP request interrupted", e);
        } catch (RuntimeException e) {
            if (isClosed()) {
                throw new IOException("Sync HTTP request was cancelled", e);
            }
            throw e;
        }
    }

    private HttpResponse<InputStream> sendScopedGet(String path, String accept) throws IOException {
        String requestTarget = validateScopedRequestTarget(path);
        // The zone is only used for socket resolution; build metadata URI from
        // the zone-free authority because java.net.URI rejects zone IDs with
        // characters such as hyphens in some forms.
        URI uri = URI.create("http://" + hostHeader + requestTarget);
        InetAddress address;
        try {
            address = InetAddress.getByName(scopedAddress);
        } catch (UnknownHostException e) {
            throw new IOException("Could not resolve scoped IPv6 host " + scopedAddress, e);
        }
        if (!(address instanceof Inet6Address)) {
            throw new IOException("Scoped host is not an IPv6 address: " + scopedAddress);
        }

        long deadlineNanos = System.nanoTime() + requestTimeout.toNanos();
        Socket socket = new Socket();
        boolean success = false;
        try {
            synchronized (stateLock) {
                if (closed) {
                    throw new IOException("SyncHttpClient is closed");
                }
                activeSockets.add(socket);
            }
            long remainingMillis = remainingMillis(deadlineNanos);
            if (remainingMillis <= 0) {
                throw requestTimedOut();
            }
            int connectMillis = durationMillis(connectTimeout);
            int actualConnectMillis = (int) Math.min(connectMillis, Math.min(Integer.MAX_VALUE, remainingMillis));
            try {
                socket.connect(new InetSocketAddress(address, port), Math.max(1, actualConnectMillis));
            } catch (IOException e) {
                if (isClosed()) {
                    throw new IOException("Sync HTTP request was cancelled", e);
                }
                throw new IOException("Could not connect to scoped IPv6 host "
                        + scopedAddress + ":" + port + ": " + e.getMessage(), e);
            }
            if (isClosed()) {
                throw new IOException("Sync HTTP request was cancelled");
            }
            if (remainingMillis(deadlineNanos) <= 0) {
                throw requestTimedOut();
            }

            String request = "GET " + requestTarget + " HTTP/1.1\r\n"
                    + "Host: " + hostHeader + "\r\n"
                    + "Accept: " + accept + "\r\n"
                    + "Connection: close\r\n"
                    + "\r\n";
            OutputStream out = socket.getOutputStream();
            out.write(request.getBytes(StandardCharsets.ISO_8859_1));
            out.flush();

            ScopedSocketInputStream socketInput =
                    new ScopedSocketInputStream(socket, socket.getInputStream(), deadlineNanos);
            BufferedInputStream buffered = new BufferedInputStream(socketInput, 8192);

            int status = 0;
            Map<String, List<String>> headers = Collections.emptyMap();
            for (int interim = 0; ; interim++) {
                String statusLine = readResponseLine(buffered);
                if (statusLine == null) {
                    throw new IOException("HTTP server closed connection before sending a response");
                }
                status = parseStatusCode(statusLine);
                headers = readResponseHeaders(buffered);
                if (status >= 100 && status < 200) {
                    if (interim >= 4) {
                        throw new IOException("Too many interim HTTP responses");
                    }
                    continue;
                }
                break;
            }

            String transferEncoding = firstHeader(headers, "Transfer-Encoding");
            Map<String, List<String>> responseHeaders = headers;
            InputStream framed;
            if (status == 204 || status == 304) {
                framed = InputStream.nullInputStream();
            } else if (transferEncoding != null) {
                if (!isChunkedTransferEncoding(transferEncoding)) {
                    throw new IOException("Unsupported Transfer-Encoding header: " + transferEncoding);
                }
                framed = new ChunkedInputStream(buffered);
                responseHeaders = withoutHeader(headers, "Content-Length");
            } else {
                long contentLength = parseContentLength(headers);
                if (contentLength >= 0) {
                    framed = new FixedLengthInputStream(buffered, contentLength);
                } else {
                    framed = buffered;
                }
            }

            // The request deadline covers connect, request write, and response
            // status/headers only. Once the body framing is known, body reads
            // are governed by the read-idle timeout (and the idle watchdog),
            // matching the java.net.http path.
            socketInput.enterBodyPhase();
            InputStream body = new ScopedConnectionInputStream(socket, framed);
            HttpRequest requestInfo = HttpRequest.newBuilder(uri)
                    .GET()
                    .timeout(requestTimeout)
                    .header("Accept", accept)
                    .build();
            ScopedHttpResponse response = new ScopedHttpResponse(
                    requestInfo, uri, status,
                    HttpHeaders.of(responseHeaders, (name, value) -> true), body);
            success = true;
            return response;
        } catch (IOException e) {
            if (isClosed()) {
                throw new IOException("Sync HTTP request was cancelled", e);
            }
            throw e;
        } finally {
            if (!success) {
                closeActiveSocket(socket);
            }
        }
    }

    private static String validateScopedRequestTarget(String path) {
        if (path == null || path.isEmpty() || path.charAt(0) != '/') {
            throw new IllegalArgumentException("Scoped HTTP request path must start with '/'");
        }
        for (int i = 0; i < path.length(); i++) {
            char c = path.charAt(i);
            boolean allowed = (c >= '0' && c <= '9')
                    || (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || c == '/' || c == '.' || c == '_' || c == '-';
            if (!allowed) {
                throw new IllegalArgumentException("Scoped HTTP request path contains an invalid character");
            }
        }
        return path;
    }

    private static long remainingMillis(long deadlineNanos) {
        long remainingNanos = deadlineNanos - System.nanoTime();
        if (remainingNanos <= 0) {
            return 0;
        }
        return Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remainingNanos));
    }

    private static int durationMillis(Duration duration) {
        long millis;
        try {
            millis = duration.toMillis();
        } catch (ArithmeticException e) {
            return Integer.MAX_VALUE;
        }
        return (int) Math.max(1L, Math.min(Integer.MAX_VALUE, millis));
    }

    private IOException requestTimedOut() {
        return new IOException("HTTP request timed out after " + requestTimeout.toMillis() + " ms");
    }

    private void closeActiveSocket(Socket socket) {
        synchronized (stateLock) {
            activeSockets.remove(socket);
        }
        closeQuietly(socket);
    }

    private static String readResponseLine(InputStream in) throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        while (true) {
            int b = in.read();
            if (b == -1) {
                if (line.size() == 0) {
                    return null;
                }
                throw new IOException("Unexpected end of HTTP response headers");
            }
            if (b == '\n') {
                break;
            }
            if (line.size() >= MAX_RESPONSE_HEADER_LINE) {
                throw new IOException("HTTP response header line is too long");
            }
            line.write(b);
        }
        byte[] bytes = line.toByteArray();
        int length = bytes.length;
        if (length > 0 && bytes[length - 1] == '\r') {
            length--;
        }
        return new String(bytes, 0, length, StandardCharsets.ISO_8859_1);
    }

    private static int parseStatusCode(String statusLine) throws IOException {
        String[] parts = statusLine.split(" ", 3);
        if (parts.length < 2 || !parts[0].startsWith("HTTP/")) {
            throw new IOException("Invalid HTTP status line: " + statusLine);
        }
        int status;
        try {
            status = Integer.parseInt(parts[1]);
        } catch (NumberFormatException e) {
            throw new IOException("Invalid HTTP status code: " + statusLine, e);
        }
        if (status < 100 || status > 599) {
            throw new IOException("Invalid HTTP status code: " + statusLine);
        }
        return status;
    }

    private static Map<String, List<String>> readResponseHeaders(InputStream in) throws IOException {
        Map<String, List<String>> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        int count = 0;
        while (true) {
            String line = readResponseLine(in);
            if (line == null) {
                throw new IOException("Unexpected end of HTTP response headers");
            }
            if (line.isEmpty()) {
                return headers;
            }
            if (++count > MAX_RESPONSE_HEADERS) {
                throw new IOException("Too many HTTP response headers");
            }
            int colon = line.indexOf(':');
            if (colon <= 0) {
                throw new IOException("Malformed HTTP response header: " + line);
            }
            String name = line.substring(0, colon).trim();
            if (name.isEmpty()) {
                throw new IOException("Malformed HTTP response header: " + line);
            }
            String value = line.substring(colon + 1).trim();
            headers.computeIfAbsent(name, key -> new ArrayList<>()).add(value);
        }
    }

    private static String firstHeader(Map<String, List<String>> headers, String name) {
        List<String> values = headers.get(name);
        if (values == null || values.isEmpty()) {
            return null;
        }
        return String.join(",", values);
    }

    private static boolean isChunkedTransferEncoding(String headerValue) {
        String[] parts = headerValue.split(",", -1);
        if (parts.length != 1) {
            return false;
        }
        return parts[0].trim().equalsIgnoreCase("chunked");
    }

    private static long parseContentLength(Map<String, List<String>> headers) throws IOException {
        List<String> values = headers.get("Content-Length");
        if (values == null || values.isEmpty()) {
            return -1;
        }
        if (values.size() != 1) {
            throw new IOException("Duplicate Content-Length header: " + values);
        }
        String raw = values.get(0);
        if (raw.indexOf(',') >= 0) {
            throw new IOException("Duplicate Content-Length header: " + raw);
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            throw new IOException("Invalid Content-Length header: " + raw);
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c < '0' || c > '9') {
                throw new IOException("Invalid Content-Length header: " + raw);
            }
        }
        long length;
        try {
            length = Long.parseLong(trimmed);
        } catch (NumberFormatException e) {
            throw new IOException("Invalid Content-Length header: " + raw, e);
        }
        if (length < 0) {
            throw new IOException("Invalid Content-Length header: " + raw);
        }
        return length;
    }

    private static Map<String, List<String>> withoutHeader(Map<String, List<String>> headers, String name) {
        Map<String, List<String>> filtered = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
            if (!entry.getKey().equalsIgnoreCase(name)) {
                filtered.put(entry.getKey(), entry.getValue());
            }
        }
        return filtered;
    }

    private final class ScopedSocketInputStream extends InputStream {
        private final Socket socket;
        private final InputStream delegate;
        private final long deadlineNanos;
        private volatile boolean bodyPhase;

        private ScopedSocketInputStream(Socket socket, InputStream delegate, long deadlineNanos) {
            this.socket = socket;
            this.delegate = delegate;
            this.deadlineNanos = deadlineNanos;
        }

        private void enterBodyPhase() {
            this.bodyPhase = true;
        }

        private void prepareRead() throws IOException {
            if (isClosed()) {
                throw new IOException("Sync HTTP request was cancelled");
            }
            if (bodyPhase) {
                socket.setSoTimeout(durationMillis(readIdleTimeout));
                return;
            }
            long remainingNanos = deadlineNanos - System.nanoTime();
            if (remainingNanos <= 0) {
                throw requestTimedOut();
            }
            long millis = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remainingNanos));
            socket.setSoTimeout((int) Math.min(Integer.MAX_VALUE, millis));
        }

        private IOException translate(IOException failure) {
            if (isClosed()) {
                return new IOException("Sync HTTP request was cancelled", failure);
            }
            if (bodyPhase) {
                if (failure instanceof SocketTimeoutException) {
                    return new IOException("Timed out waiting for HTTP response body data after "
                            + readIdleTimeout.toMillis() + " ms", failure);
                }
                return failure;
            }
            if (failure instanceof SocketTimeoutException
                    || System.nanoTime() - deadlineNanos >= 0) {
                return requestTimedOut();
            }
            return failure;
        }

        @Override
        public int read() throws IOException {
            prepareRead();
            try {
                return delegate.read();
            } catch (IOException e) {
                throw translate(e);
            }
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            prepareRead();
            try {
                return delegate.read(buffer, offset, length);
            } catch (IOException e) {
                throw translate(e);
            }
        }

        @Override
        public void close() throws IOException {
            delegate.close();
        }
    }

    private static final class FixedLengthInputStream extends InputStream {
        private final InputStream delegate;
        private long remaining;

        private FixedLengthInputStream(InputStream delegate, long remaining) {
            this.delegate = delegate;
            this.remaining = remaining;
        }

        @Override
        public int read() throws IOException {
            if (remaining <= 0) {
                return -1;
            }
            int value = delegate.read();
            if (value < 0) {
                throw new EOFException("HTTP response body ended before Content-Length");
            }
            remaining--;
            return value;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            if (remaining <= 0) {
                return -1;
            }
            if (length == 0) {
                return 0;
            }
            int toRead = (int) Math.min(length, remaining);
            int read = delegate.read(buffer, offset, toRead);
            if (read < 0) {
                throw new EOFException("HTTP response body ended before Content-Length");
            }
            remaining -= read;
            return read;
        }

        @Override
        public void close() throws IOException {
            delegate.close();
        }
    }

    private static final class ChunkedInputStream extends InputStream {
        private final InputStream delegate;
        private long remainingInChunk;
        private boolean needChunkEnd;
        private boolean finished;

        private ChunkedInputStream(InputStream delegate) {
            this.delegate = delegate;
        }

        private boolean ensureChunkData() throws IOException {
            while (remainingInChunk == 0) {
                if (finished) {
                    return false;
                }
                if (needChunkEnd) {
                    String chunkEnd = readResponseLine(delegate);
                    if (chunkEnd == null || !chunkEnd.isEmpty()) {
                        throw new IOException("Malformed chunked HTTP response");
                    }
                    needChunkEnd = false;
                }
                String line = readResponseLine(delegate);
                if (line == null) {
                    throw new IOException("Unexpected end of chunked HTTP response");
                }
                int semicolon = line.indexOf(';');
                String sizeText = (semicolon >= 0 ? line.substring(0, semicolon) : line).trim();
                if (sizeText.isEmpty()) {
                    throw new IOException("Malformed chunk size in HTTP response");
                }
                for (int i = 0; i < sizeText.length(); i++) {
                    char c = sizeText.charAt(i);
                    boolean hex = (c >= '0' && c <= '9')
                            || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
                    if (!hex) {
                        throw new IOException("Malformed chunk size in HTTP response: " + sizeText);
                    }
                }
                long size;
                try {
                    size = Long.parseLong(sizeText, 16);
                } catch (NumberFormatException e) {
                    throw new IOException("Malformed chunk size in HTTP response: " + sizeText, e);
                }
                if (size < 0) {
                    throw new IOException("Malformed chunk size in HTTP response: " + sizeText);
                }
                if (size == 0) {
                    int trailerLines = 0;
                    long trailerBytes = 0;
                    while (true) {
                        String trailer = readResponseLine(delegate);
                        if (trailer == null) {
                            throw new IOException("Unexpected end of chunked HTTP response trailers");
                        }
                        if (trailer.isEmpty()) {
                            break;
                        }
                        if (++trailerLines > MAX_TRAILER_LINES) {
                            throw new IOException("Too many HTTP response trailer lines");
                        }
                        trailerBytes += trailer.length() + 2L;
                        if (trailerBytes > MAX_TRAILER_BYTES) {
                            throw new IOException("HTTP response trailers are too large");
                        }
                        int colon = trailer.indexOf(':');
                        if (colon <= 0) {
                            throw new IOException("Malformed HTTP response trailer: " + trailer);
                        }
                    }
                    finished = true;
                    return false;
                }
                remainingInChunk = size;
                needChunkEnd = true;
            }
            return true;
        }

        @Override
        public int read() throws IOException {
            if (!ensureChunkData()) {
                return -1;
            }
            int value = delegate.read();
            if (value < 0) {
                throw new EOFException("Unexpected end of chunked HTTP response");
            }
            remainingInChunk--;
            return value;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            if (length == 0) {
                return 0;
            }
            if (!ensureChunkData()) {
                return -1;
            }
            int toRead = (int) Math.min(length, remainingInChunk);
            int read = delegate.read(buffer, offset, toRead);
            if (read < 0) {
                throw new EOFException("Unexpected end of chunked HTTP response");
            }
            remainingInChunk -= read;
            return read;
        }

        @Override
        public void close() throws IOException {
            delegate.close();
        }
    }

    private final class ScopedConnectionInputStream extends InputStream {
        private final Socket socket;
        private final InputStream delegate;
        private final AtomicBoolean closed = new AtomicBoolean(false);

        private ScopedConnectionInputStream(Socket socket, InputStream delegate) {
            this.socket = socket;
            this.delegate = delegate;
        }

        @Override
        public int read() throws IOException {
            return delegate.read();
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            return delegate.read(buffer, offset, length);
        }

        @Override
        public void close() throws IOException {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            try {
                delegate.close();
            } finally {
                closeActiveSocket(socket);
            }
        }
    }

    private static final class ScopedHttpResponse implements HttpResponse<InputStream> {
        private final HttpRequest request;
        private final URI uri;
        private final int statusCode;
        private final HttpHeaders headers;
        private final InputStream body;

        private ScopedHttpResponse(HttpRequest request, URI uri, int statusCode,
                                   HttpHeaders headers, InputStream body) {
            this.request = request;
            this.uri = uri;
            this.statusCode = statusCode;
            this.headers = headers;
            this.body = body;
        }

        @Override
        public int statusCode() {
            return statusCode;
        }

        @Override
        public HttpRequest request() {
            return request;
        }

        @Override
        public Optional<HttpResponse<InputStream>> previousResponse() {
            return Optional.empty();
        }

        @Override
        public HttpHeaders headers() {
            return headers;
        }

        @Override
        public InputStream body() {
            return body;
        }

        @Override
        public Optional<SSLSession> sslSession() {
            return Optional.empty();
        }

        @Override
        public URI uri() {
            return uri;
        }

        @Override
        public HttpClient.Version version() {
            return HttpClient.Version.HTTP_1_1;
        }
    }

    private final class WatchdogInputStream extends InputStream {
        private final InputStream delegate;
        private final long idleTimeoutNanos;
        private final AtomicLong lastActivityNanos = new AtomicLong();
        private final AtomicBoolean closed = new AtomicBoolean(false);
        private final AtomicBoolean timedOut = new AtomicBoolean(false);
        private volatile ScheduledFuture<?> watchdogFuture;

        private WatchdogInputStream(InputStream delegate) {
            this.delegate = delegate;
            this.idleTimeoutNanos = readIdleTimeout.toNanos();
            this.lastActivityNanos.set(System.nanoTime());
        }

        private void startWatchdog() {
            scheduleWatchdog(idleTimeoutNanos);
        }

        private void scheduleWatchdog(long delayNanos) {
            if (closed.get()) {
                return;
            }
            long delay = Math.max(1L, delayNanos);
            try {
                watchdogFuture = IDLE_WATCHDOG.schedule(this::checkIdle, delay, TimeUnit.NANOSECONDS);
            } catch (Throwable ignored) {
                // The shared watchdog is a daemon executor; if scheduling is
                // unavailable the normal request timeout still bounds the call.
            }
        }

        private void checkIdle() {
            if (closed.get()) {
                return;
            }
            long elapsed = System.nanoTime() - lastActivityNanos.get();
            if (elapsed >= idleTimeoutNanos) {
                timedOut.set(true);
                closeQuietly(this);
            } else {
                scheduleWatchdog(idleTimeoutNanos - elapsed);
            }
        }

        private void touch() {
            lastActivityNanos.set(System.nanoTime());
        }

        private IOException translateFailure(IOException failure) {
            if (timedOut.get()) {
                return new IOException("Timed out waiting for HTTP response body data after "
                        + readIdleTimeout.toMillis() + " ms", failure);
            }
            if (closed.get()) {
                return new IOException("Sync HTTP request was cancelled", failure);
            }
            return failure;
        }

        @Override
        public int read() throws IOException {
            try {
                int value = delegate.read();
                if (value >= 0) {
                    touch();
                }
                return value;
            } catch (IOException e) {
                throw translateFailure(e);
            }
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            try {
                int read = delegate.read(buffer, offset, length);
                if (read > 0) {
                    touch();
                }
                return read;
            } catch (IOException e) {
                throw translateFailure(e);
            }
        }

        @Override
        public void close() throws IOException {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            ScheduledFuture<?> future = watchdogFuture;
            if (future != null) {
                future.cancel(false);
            }
            synchronized (stateLock) {
                activeBodies.remove(this);
            }
            delegate.close();
        }
    }

    private static MessageDigest newSha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    private static String normalizeHost(String host) {
        if (host == null) {
            throw new IllegalArgumentException("host must not be null");
        }
        if (host.isEmpty()) {
            throw new IllegalArgumentException("host must not be empty");
        }
        if (host.length() > 255) {
            throw new IllegalArgumentException("host is too long");
        }
        if (host.contains("://")) {
            throw new IllegalArgumentException("host must not include a scheme: " + host);
        }
        for (int i = 0; i < host.length(); i++) {
            char c = host.charAt(i);
            if (c <= 0x20 || c == 0x7f) {
                throw new IllegalArgumentException("host must not contain whitespace or control characters");
            }
            if (c == '/' || c == '\\' || c == '?' || c == '#' || c == '@') {
                throw new IllegalArgumentException("host contains an invalid character: " + host);
            }
        }
        boolean hasColon = host.indexOf(':') >= 0;
        if (hasColon) {
            String inner;
            if (host.startsWith("[") || host.endsWith("]")) {
                if (!host.startsWith("[") || !host.endsWith("]") || host.length() <= 2) {
                    throw new IllegalArgumentException("Invalid IPv6 host literal: " + host);
                }
                inner = host.substring(1, host.length() - 1);
                if (inner.indexOf('[') >= 0 || inner.indexOf(']') >= 0) {
                    throw new IllegalArgumentException("Invalid IPv6 host literal: " + host);
                }
            } else {
                inner = host;
            }
            if (inner.indexOf(':') < 0) {
                throw new IllegalArgumentException("Invalid IPv6 host literal: " + host);
            }
            String addressPart = inner;
            String zone = null;
            int percent = inner.indexOf('%');
            if (percent >= 0) {
                if (inner.indexOf('%', percent + 1) >= 0) {
                    throw new IllegalArgumentException("Invalid IPv6 zone ID: " + host);
                }
                addressPart = inner.substring(0, percent);
                zone = inner.substring(percent + 1);
                validateZoneId(zone, host);
            }
            if (addressPart.isEmpty() || addressPart.indexOf(':') < 0) {
                throw new IllegalArgumentException("Invalid IPv6 host literal: " + host);
            }
            for (int i = 0; i < addressPart.length(); i++) {
                char c = addressPart.charAt(i);
                boolean allowed = (c >= '0' && c <= '9')
                        || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F')
                        || c == ':' || c == '.';
                if (!allowed) {
                    throw new IllegalArgumentException("Invalid IPv6 host literal: " + host);
                }
            }
            try {
                if (!(InetAddress.getByName(addressPart) instanceof Inet6Address)) {
                    throw new IllegalArgumentException("Invalid IPv6 host literal: " + host);
                }
            } catch (UnknownHostException e) {
                throw new IllegalArgumentException("Invalid IPv6 host literal: " + host, e);
            }
            String normalized = zone == null ? addressPart : addressPart + "%" + zone;
            return "[" + normalized + "]";
        }
        if (host.indexOf('[') >= 0 || host.indexOf(']') >= 0) {
            throw new IllegalArgumentException("host contains an invalid character: " + host);
        }
        for (int i = 0; i < host.length(); i++) {
            char c = host.charAt(i);
            boolean allowed = (c >= '0' && c <= '9')
                    || (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || c == '.' || c == '-' || c == '_';
            if (!allowed) {
                throw new IllegalArgumentException("host contains an invalid character: " + host);
            }
        }
        return host;
    }

    private static void validateZoneId(String zone, String host) {
        if (zone.isEmpty()) {
            throw new IllegalArgumentException("IPv6 zone ID must not be empty: " + host);
        }
        if (zone.length() > MAX_ZONE_LENGTH) {
            throw new IllegalArgumentException("IPv6 zone ID is too long: " + host);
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
                throw new IllegalArgumentException("IPv6 zone ID contains an invalid character: " + host);
            }
        }
        if (allDigits) {
            long value;
            try {
                value = Long.parseLong(zone);
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("IPv6 numeric zone ID is out of range: " + host, e);
            }
            if (value < 1 || value > Integer.MAX_VALUE) {
                throw new IllegalArgumentException(
                        "IPv6 numeric zone ID must be between 1 and " + Integer.MAX_VALUE + ": " + host);
            }
        }
    }
}
