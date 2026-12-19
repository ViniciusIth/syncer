package dev.viniciusith.syncer.core;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * Dependency-free HTTP/1.1 server exposing the Syncer manifest and files.
 */
public final class SyncHttpServer implements AutoCloseable {
    private static final System.Logger LOG = System.getLogger(SyncHttpServer.class.getName());
    private static final int MAX_REQUEST_PATH_LENGTH = 2048;
    private static final int WORKER_THREADS = 4;
    private static final int WORKER_QUEUE_CAPACITY = 64;
    private static final AtomicInteger THREAD_COUNTER = new AtomicInteger();

    private final String bindAddress;
    private final int requestedPort;
    private final Supplier<ResolvedManifest> contentSupplier;

    private HttpServer server;
    private ExecutorService executor;
    private volatile boolean running;
    private int boundPort = -1;

    public SyncHttpServer(String bindAddress, int port, Supplier<ResolvedManifest> contentSupplier) {
        Validation.requireNonBlank(bindAddress, "bindAddress");
        if (port < 0 || port > 65535) {
            throw new IllegalArgumentException("port must be between 0 and 65535: " + port);
        }
        Validation.requireNonNull(contentSupplier, "contentSupplier");
        this.bindAddress = bindAddress;
        this.requestedPort = port;
        this.contentSupplier = contentSupplier;
    }

    public synchronized void start() throws IOException {
        if (running) {
            return;
        }
        InetSocketAddress address;
        try {
            address = new InetSocketAddress(bindAddress, requestedPort);
        } catch (IllegalArgumentException e) {
            throw new IOException("Invalid bind address: " + bindAddress, e);
        }
        HttpServer created = HttpServer.create(address, 0);
        ThreadFactory threadFactory = runnable -> {
            Thread thread = new Thread(runnable, "syncer-http-" + THREAD_COUNTER.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
        ThreadPoolExecutor pool = new ThreadPoolExecutor(
                WORKER_THREADS,
                WORKER_THREADS,
                0L,
                TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(WORKER_QUEUE_CAPACITY),
                threadFactory,
                new ThreadPoolExecutor.CallerRunsPolicy());
        created.setExecutor(pool);
        created.createContext("/", this::handle);
        try {
            created.start();
        } catch (RuntimeException e) {
            created.stop(0);
            pool.shutdownNow();
            throw new IOException("Failed to start sync HTTP server", e);
        }
        this.server = created;
        this.executor = pool;
        this.boundPort = created.getAddress().getPort();
        this.running = true;
        LOG.log(System.Logger.Level.DEBUG, "Sync HTTP server listening on " + created.getAddress());
    }

    public synchronized int port() {
        HttpServer current = server;
        if (current != null) {
            return current.getAddress().getPort();
        }
        return boundPort >= 0 ? boundPort : requestedPort;
    }

    public boolean isRunning() {
        return running;
    }

    public synchronized void stop() {
        running = false;
        HttpServer current = server;
        server = null;
        if (current != null) {
            current.stop(0);
        }
        ExecutorService pool = executor;
        executor = null;
        if (pool != null) {
            pool.shutdownNow();
        }
    }

    @Override
    public void close() {
        stop();
    }

    private void handle(HttpExchange exchange) throws IOException {
        try {
            String method = exchange.getRequestMethod();
            URI uri = exchange.getRequestURI();
            String rawPath = uri == null ? null : uri.getRawPath();
            if (!"GET".equals(method)) {
                sendEmpty(exchange, 405, Map.of("Allow", "GET"));
                return;
            }
            if (uri == null || rawPath == null || rawPath.isEmpty()
                    || rawPath.length() > MAX_REQUEST_PATH_LENGTH
                    || uri.getRawQuery() != null) {
                sendEmpty(exchange, 404, null);
                return;
            }
            if (!requestHasEmptyBody(exchange)) {
                sendEmpty(exchange, 400, null);
                return;
            }
            if (rawPath.equals(SyncProtocol.MANIFEST_PATH)) {
                handleManifest(exchange);
                return;
            }
            if (rawPath.startsWith(SyncProtocol.FILE_PATH_PREFIX)) {
                String sha256 = rawPath.substring(SyncProtocol.FILE_PATH_PREFIX.length());
                if (!Validation.isSha256Hex(sha256)) {
                    sendEmpty(exchange, 404, null);
                    return;
                }
                handleFile(exchange, sha256);
                return;
            }
            sendEmpty(exchange, 404, null);
        } catch (Throwable t) {
            LOG.log(System.Logger.Level.WARNING, "Error handling sync HTTP request: " + t);
            try {
                sendEmpty(exchange, 500, null);
            } catch (IOException ignored) {
                // Connection is already unusable.
            }
        } finally {
            exchange.close();
        }
    }

    private static boolean requestHasEmptyBody(HttpExchange exchange) {
        String contentLength = exchange.getRequestHeaders().getFirst("Content-Length");
        if (contentLength != null) {
            try {
                if (Long.parseLong(contentLength.trim()) > 0) {
                    return false;
                }
            } catch (NumberFormatException e) {
                return false;
            }
        }
        return exchange.getRequestHeaders().getFirst("Transfer-Encoding") == null;
    }

    private void handleManifest(HttpExchange exchange) throws IOException {
        ResolvedManifest resolved;
        try {
            resolved = contentSupplier.get();
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "Manifest supplier failed: " + e.getMessage());
            resolved = null;
        }
        if (resolved == null) {
            sendEmpty(exchange, 503, null);
            return;
        }
        byte[] body;
        try {
            body = resolved.manifest().toJson().getBytes(StandardCharsets.UTF_8);
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "Could not serialize manifest: " + e.getMessage());
            sendEmpty(exchange, 503, null);
            return;
        }
        if (body.length > SyncProtocol.MAX_MANIFEST_BYTES) {
            LOG.log(System.Logger.Level.WARNING,
                    "Manifest exceeds maximum size of " + SyncProtocol.MAX_MANIFEST_BYTES + " bytes");
            sendEmpty(exchange, 503, null);
            return;
        }
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(200, body.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
        }
    }

    private void handleFile(HttpExchange exchange, String sha256) throws IOException {
        ResolvedManifest resolved;
        try {
            resolved = contentSupplier.get();
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "Content supplier failed: " + e.getMessage());
            resolved = null;
        }
        if (resolved == null) {
            sendEmpty(exchange, 503, null);
            return;
        }
        SyncManifest manifest = resolved.manifest();
        boolean present = false;
        long expectedSize = -1;
        for (ModEntry mod : manifest.mods()) {
            if (mod.sha256().equals(sha256)) {
                if (present && expectedSize != mod.size()) {
                    sendEmpty(exchange, 404, null);
                    return;
                }
                expectedSize = mod.size();
                present = true;
            }
        }
        for (ConfigEntry config : manifest.configs()) {
            if (config.sha256().equals(sha256)) {
                if (present && expectedSize != config.size()) {
                    sendEmpty(exchange, 404, null);
                    return;
                }
                expectedSize = config.size();
                present = true;
            }
        }
        if (!present) {
            sendEmpty(exchange, 404, null);
            return;
        }
        Path path = resolved.filesBySha256().get(sha256);
        if (path == null || Files.isSymbolicLink(path)
                || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            sendEmpty(exchange, 404, null);
            return;
        }
        long actualSize;
        try {
            actualSize = Files.size(path);
        } catch (IOException e) {
            sendEmpty(exchange, 404, null);
            return;
        }
        if (actualSize != expectedSize) {
            LOG.log(System.Logger.Level.WARNING,
                    "File size mismatch for " + sha256 + ": manifest " + expectedSize + ", disk " + actualSize);
            sendEmpty(exchange, 404, null);
            return;
        }
        exchange.getResponseHeaders().set("Content-Type", "application/octet-stream");
        if (expectedSize == 0) {
            exchange.getResponseHeaders().set("Content-Length", "0");
            exchange.sendResponseHeaders(200, -1);
            return;
        }
        exchange.sendResponseHeaders(200, expectedSize);
        try (InputStream in = Files.newInputStream(path);
             OutputStream out = exchange.getResponseBody()) {
            byte[] buffer = new byte[64 * 1024];
            long remaining = expectedSize;
            while (remaining > 0) {
                int toRead = (int) Math.min(buffer.length, remaining);
                int read = in.read(buffer, 0, toRead);
                if (read == -1) {
                    LOG.log(System.Logger.Level.WARNING, "File became truncated while serving " + sha256);
                    break;
                }
                if (read > 0) {
                    out.write(buffer, 0, read);
                    remaining -= read;
                }
            }
        } catch (IOException e) {
            LOG.log(System.Logger.Level.WARNING, "Error streaming file " + sha256 + ": " + e.getMessage());
        }
    }

    private static void sendEmpty(HttpExchange exchange, int status, Map<String, String> headers)
            throws IOException {
        if (headers != null) {
            for (Map.Entry<String, String> entry : headers.entrySet()) {
                exchange.getResponseHeaders().set(entry.getKey(), entry.getValue());
            }
        }
        exchange.sendResponseHeaders(status, -1);
    }
}
