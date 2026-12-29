package com.minecraftcitiesnetwork.pluginInfrastructure.updater;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** A local HTTP server that answers the way GitHub's release API does. */
final class FakeGitHub implements AutoCloseable {

    /** Every request's path and query, in order. */
    final List<String> requests = new CopyOnWriteArrayList<>();
    final List<String> userAgents = new CopyOnWriteArrayList<>();

    private final HttpServer server;
    private final ExecutorService threads = Executors.newCachedThreadPool();
    private final Map<String, HttpHandler> handlers = new ConcurrentHashMap<>();
    private final CountDownLatch closed = new CountDownLatch(1);

    FakeGitHub() throws IOException {
        this.server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        this.server.setExecutor(this.threads);
        this.server.createContext("/", exchange -> {
            this.requests.add(exchange.getRequestURI().toString());
            this.userAgents.add(exchange.getRequestHeaders().getFirst("User-Agent"));
            HttpHandler handler = this.handlers.get(exchange.getRequestURI().getPath());
            if (handler == null) {
                respond(exchange, 404, new byte[0]);
            } else {
                handler.handle(exchange);
            }
        });
        this.server.start();
    }

    URI uri(String path) {
        return URI.create("http://127.0.0.1:" + this.server.getAddress().getPort() + path);
    }

    void on(String path, HttpHandler handler) {
        this.handlers.put(path, handler);
    }

    void serve(String path, int status, byte[] body) {
        on(path, exchange -> respond(exchange, status, body));
    }

    void serve(String path, int status, String body) {
        serve(path, status, body.getBytes(StandardCharsets.UTF_8));
    }

    /** Sends one byte of a longer body, then nothing until this server closes. */
    void stall(String path) {
        on(path, exchange -> {
            exchange.sendResponseHeaders(200, 1000);
            exchange.getResponseBody().write(1);
            exchange.getResponseBody().flush();
            try {
                this.closed.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            exchange.close();
        });
    }

    long requestsTo(String pathPrefix) {
        return this.requests.stream().filter(request -> request.startsWith(pathPrefix)).count();
    }

    static JsonObject release(String tag, JsonObject... assets) {
        JsonObject release = new JsonObject();
        release.addProperty("tag_name", tag);
        release.addProperty("html_url", "https://github.com/o/r/releases/tag/" + tag);
        release.addProperty("draft", false);
        release.addProperty("prerelease", false);
        JsonArray array = new JsonArray();
        for (JsonObject asset : assets) {
            array.add(asset);
        }
        release.add("assets", array);
        return release;
    }

    static JsonObject asset(String name, long size, String digest, URI downloadUrl) {
        JsonObject asset = new JsonObject();
        asset.addProperty("name", name);
        asset.addProperty("size", size);
        if (digest == null) {
            asset.add("digest", JsonNull.INSTANCE);
        } else {
            asset.addProperty("digest", digest);
        }
        asset.addProperty("browser_download_url", downloadUrl.toString());
        return asset;
    }

    static String json(JsonObject... releases) {
        JsonArray array = new JsonArray();
        for (JsonObject release : releases) {
            array.add(release);
        }
        return array.toString();
    }

    static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }

    static void respond(HttpExchange exchange, int status, byte[] body) throws IOException {
        exchange.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
        if (body.length > 0) {
            exchange.getResponseBody().write(body);
        }
        exchange.close();
    }

    @Override
    public void close() {
        this.closed.countDown();
        this.server.stop(0);
        this.threads.shutdownNow();
    }
}
