package xyz.zcraft.seira.agent;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import xyz.zcraft.seira.bot.data.Attachment;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.Comparator;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

final class ImageCache {
    private static final Logger LOG = LogManager.getLogger(ImageCache.class);
    private static final Path ROOT = Path.of("data", "agent-images").toAbsolutePath();
    private static final int MAX_IMAGE = 8 * 1024 * 1024;
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NORMAL).build();

    static String fetchDataUrl(String rawUrl, String fallbackContentType) {
        if (rawUrl == null || rawUrl.isBlank()) return null;
        String url = rawUrl.trim();
        if (url.regionMatches(true, 0, "data:", 0, 5)) return url;
        if (url.startsWith("//")) url = "https:" + url;

        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException e) {
            LOG.warn("Invalid image URL: {}", rawUrl);
            return null;
        }
        if (uri.getHost() == null || uri.getUserInfo() != null
                || !("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))) {
            LOG.warn("Unsupported image URL scheme: {}", rawUrl);
            return null;
        }

        try {
            var request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(20)).GET().build();
            var response = HTTP.send(request, HttpResponse.BodyHandlers.ofInputStream());
            byte[] bytes;
            try (var body = response.body()) {
                CompletableFuture.delayedExecutor(20, TimeUnit.SECONDS).execute(() -> {
                    try {
                        body.close();
                    } catch (Exception ignored) {
                    }
                });
                if (response.statusCode() != 200) {
                    LOG.warn("Image download failed with HTTP {} for {}", response.statusCode(), uri);
                    return null;
                }
                bytes = body.readNBytes(MAX_IMAGE + 1);
                if (bytes.length == 0 || bytes.length > MAX_IMAGE) {
                    LOG.warn("Image size invalid ({} bytes) for {}", bytes.length, uri);
                    return null;
                }
            }
            String mimeType = resolveImageMimeType(
                    response.headers().firstValue("Content-Type").orElse(null),
                    fallbackContentType,
                    bytes
            );
            if (mimeType == null) {
                LOG.warn("Downloaded content is not a recognized image for {}", uri);
                return null;
            }
            return "data:" + mimeType + ";base64," + Base64.getEncoder().encodeToString(bytes);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            LOG.warn("Interrupted while downloading image {}", uri);
            return null;
        } catch (Exception e) {
            LOG.warn("Failed to download image {}: {}", uri, e.getMessage());
            return null;
        }
    }

    static String resolveImageMimeType(String responseContentType, String fallbackContentType, byte[] bytes) {
        String detected = sniffImageMimeType(bytes);
        if (detected != null) return detected;

        String fromHeader = normalizeImageMimeType(responseContentType);
        if (fromHeader != null) return fromHeader;

        return normalizeImageMimeType(fallbackContentType);
    }

    private static String normalizeImageMimeType(String contentType) {
        if (contentType == null || contentType.isBlank()) return null;
        String mime = contentType.split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
        if (!mime.startsWith("image/") || mime.equals("image/*")) return null;
        return mime;
    }

    private static String sniffImageMimeType(byte[] bytes) {
        if (bytes == null || bytes.length < 4) return null;
        if (bytes[0] == (byte) 0x89 && bytes[1] == 0x50 && bytes[2] == 0x4E && bytes[3] == 0x47) {
            return "image/png";
        }
        if (bytes[0] == (byte) 0xFF && bytes[1] == (byte) 0xD8 && bytes[2] == (byte) 0xFF) {
            return "image/jpeg";
        }
        if (bytes[0] == 'G' && bytes[1] == 'I' && bytes[2] == 'F' && bytes[3] == '8') {
            return "image/gif";
        }
        if (bytes.length >= 12
                && bytes[0] == 'R' && bytes[1] == 'I' && bytes[2] == 'F' && bytes[3] == 'F'
                && bytes[8] == 'W' && bytes[9] == 'E' && bytes[10] == 'B' && bytes[11] == 'P') {
            return "image/webp";
        }
        if (bytes[0] == 'B' && bytes[1] == 'M') {
            return "image/bmp";
        }
        return null;
    }

    static Attachment capture(Attachment attachment) throws Exception {
        String url = attachment.url();
        if (url.startsWith("//")) url = "https:" + url;
        var request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(20)).GET().build();
        byte[] bytes;
        var response = HTTP.send(request, HttpResponse.BodyHandlers.ofInputStream());
        try (var body = response.body()) {
            CompletableFuture.delayedExecutor(20, TimeUnit.SECONDS).execute(() -> {
                try {
                    body.close();
                } catch (Exception ignored) {
                }
            });
            if (response.statusCode() != 200) throw new java.io.IOException("Image download failed");
            bytes = body.readNBytes(MAX_IMAGE + 1);
            if (bytes.length == 0 || bytes.length > MAX_IMAGE)
                throw new java.io.IOException("Image size exceeds limit");
        }
        Path path = ROOT.resolve(UUID.randomUUID() + ".image");
        synchronized (ImageCache.class) {
            Files.createDirectories(ROOT);
            prune();
            Files.write(path, bytes);
        }
        return new Attachment(attachment.contentType(), attachment.filename(), bytes.length, path.toUri().toString());
    }

    private static void prune() throws Exception {
        try (var paths = Files.list(ROOT)) {
            var files = paths.filter(p -> p.getFileName().toString().endsWith(".image"))
                    .sorted(Comparator.comparingLong(p -> p.toFile().lastModified())).toList();
            long total = 0;
            for (Path path : files) total += Files.size(path);
            for (Path path : files) {
                if (System.currentTimeMillis() - Files.getLastModifiedTime(path).toMillis() > 86_400_000L
                        || total > 128L * 1024 * 1024 - MAX_IMAGE) {
                    total -= Files.size(path);
                    Files.deleteIfExists(path);
                }
            }
        }
    }

    static String dataUrl(Attachment attachment) {
        try {
            Path path = Path.of(URI.create(attachment.url())).toAbsolutePath().normalize();
            if (!path.getParent().equals(ROOT) || !Files.exists(path)) return null;
            if (System.currentTimeMillis() - Files.getLastModifiedTime(path).toMillis() > 86_400_000L) return null;
            return "data:" + attachment.contentType().split(";", 2)[0] + ";base64,"
                    + Base64.getEncoder().encodeToString(Files.readAllBytes(path));
        } catch (Exception ignored) {
            return null;
        }
    }
}
