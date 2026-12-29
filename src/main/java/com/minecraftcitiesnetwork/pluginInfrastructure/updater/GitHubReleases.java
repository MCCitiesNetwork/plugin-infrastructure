package com.minecraftcitiesnetwork.pluginInfrastructure.updater;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** Reads a public repository's releases and downloads their files. Every method blocks. */
final class GitHubReleases implements AutoCloseable {

    private static final String USER_AGENT = "plugin-infrastructure-updater";
    private static final String SHA256_PREFIX = "sha256:";
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);
    private static final Duration LIST_LIMIT = Duration.ofMinutes(1);

    private final URI apiBase;
    private final Duration downloadLimit;
    private final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NORMAL) // never from https to http
            .build();

    GitHubReleases() {
        this(URI.create("https://api.github.com"), Duration.ofMinutes(10));
    }

    /**
     * @param apiBase       the API's address; files must be served over the same scheme
     * @param downloadLimit the longest one file's download may take
     */
    GitHubReleases(@NotNull URI apiBase, @NotNull Duration downloadLimit) {
        this.apiBase = apiBase;
        this.downloadLimit = downloadLimit;
    }

    /** The repository's recent releases, without drafts, pre-releases and tags that are not versions. */
    @NotNull List<Release> list(@NotNull String repository) throws IOException, InterruptedException {
        URI uri = URI.create(this.apiBase + "/repos/" + repository + "/releases?per_page=100");
        HttpResponse<InputStream> response = this.client.send(
                request(uri).header("Accept", "application/vnd.github+json").build(),
                HttpResponse.BodyHandlers.ofInputStream());
        String body;
        try (InputStream in = response.body()) {
            requireOk(response, "the releases of " + repository);
            closeAfter(in, this.downloadLimit.compareTo(LIST_LIMIT) < 0 ? this.downloadLimit : LIST_LIMIT);
            body = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        try {
            List<Release> releases = new ArrayList<>();
            for (JsonElement element : JsonParser.parseString(body).getAsJsonArray()) {
                parseRelease(element.getAsJsonObject()).ifPresent(releases::add);
            }
            return releases;
        } catch (RuntimeException e) {
            // Gson reports an unexpected shape with several unchecked types, null members included.
            throw new IOException("GitHub sent an unexpected answer for the releases of " + repository, e);
        }
    }

    /**
     * Downloads a file and checks its size and hash. {@code target} exists afterwards only if both
     * match.
     */
    void download(@NotNull Release.Asset asset, @NotNull Path target) throws IOException, InterruptedException {
        if (asset.sha256() == null) {
            throw new IOException(asset.name() + " has no SHA-256 to check against");
        }
        if (!this.apiBase.getScheme().equalsIgnoreCase(asset.downloadUrl().getScheme())) {
            throw new IOException(asset.name() + " is not served over " + this.apiBase.getScheme());
        }
        boolean verified = false;
        try {
            String actual = fetch(asset, target);
            if (!actual.equalsIgnoreCase(asset.sha256())) {
                throw new IOException(asset.name() + " does not match its SHA-256: expected " + asset.sha256()
                        + " but was " + actual);
            }
            verified = true;
        } finally {
            if (!verified) {
                Files.deleteIfExists(target);
            }
        }
    }

    /** Aborts any request in progress. */
    @Override
    public void close() {
        this.client.shutdownNow();
    }

    private @NotNull String fetch(@NotNull Release.Asset asset, @NotNull Path target)
            throws IOException, InterruptedException {
        MessageDigest digest = sha256();
        HttpResponse<InputStream> response = this.client.send(request(asset.downloadUrl()).build(),
                HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream in = response.body(); OutputStream out = Files.newOutputStream(target)) {
            requireOk(response, asset.name());
            closeAfter(in, this.downloadLimit);

            byte[] buffer = new byte[16 * 1024];
            long total = 0;
            int read;
            while ((read = in.read(buffer)) != -1) {
                total += read;
                if (total > asset.size()) {
                    throw new IOException(asset.name() + " is larger than the " + asset.size() + " bytes listed");
                }
                digest.update(buffer, 0, read);
                out.write(buffer, 0, read);
            }
            if (total != asset.size()) {
                throw new IOException(asset.name() + " is incomplete: " + total + " of " + asset.size() + " bytes");
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static @NotNull HttpRequest.Builder request(@NotNull URI uri) {
        return HttpRequest.newBuilder(uri).timeout(REQUEST_TIMEOUT).header("User-Agent", USER_AGENT);
    }

    private static void requireOk(@NotNull HttpResponse<?> response, @NotNull String what) throws IOException {
        if (response.statusCode() != 200) {
            throw new IOException("GitHub answered with status " + response.statusCode() + " for " + what);
        }
    }

    private static @NotNull Optional<Release> parseRelease(@NotNull JsonObject json) {
        String tag = json.get("tag_name").getAsString();
        Optional<ReleaseVersion> version = ReleaseVersion.parse(tag);
        if (version.isEmpty() || json.get("draft").getAsBoolean() || json.get("prerelease").getAsBoolean()) {
            return Optional.empty();
        }
        Map<String, Release.Asset> assets = new HashMap<>();
        for (JsonElement element : json.getAsJsonArray("assets")) {
            JsonObject asset = element.getAsJsonObject();
            String name = asset.get("name").getAsString();
            assets.put(name, new Release.Asset(name, asset.get("size").getAsLong(), hash(asset.get("digest")),
                    URI.create(asset.get("browser_download_url").getAsString())));
        }
        return Optional.of(new Release(version.get(), json.get("html_url").getAsString(), Map.copyOf(assets)));
    }

    private static @Nullable String hash(@Nullable JsonElement digest) {
        if (digest == null || digest.isJsonNull() || !digest.getAsString().startsWith(SHA256_PREFIX)) {
            return null;
        }
        return digest.getAsString().substring(SHA256_PREFIX.length());
    }

    private static @NotNull MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("Every Java platform provides SHA-256", e);
        }
    }

    /** Abandons a stalled body. The request timeout ends with the headers, so a body needs its own limit. */
    private static void closeAfter(@NotNull InputStream in, @NotNull Duration limit) {
        CompletableFuture.delayedExecutor(limit.toMillis(), TimeUnit.MILLISECONDS).execute(() -> {
            try {
                in.close();
            } catch (IOException e) {
                // The reader reports the failure.
            }
        });
    }
}
