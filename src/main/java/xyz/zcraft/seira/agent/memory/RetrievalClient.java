package xyz.zcraft.seira.agent.memory;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.apache.logging.log4j.LogManager;
import xyz.zcraft.seira.config.AgentConfig;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

final class RetrievalClient implements AutoCloseable {
    private final AgentConfig config;
    private final MemoryStore store;
    private final HttpClient client;
    private final Map<String, Long> cooldown = new ConcurrentHashMap<>();
    private final String embedding;
    private final String rerank;

    RetrievalClient(AgentConfig config, MemoryStore store) {
        this.config = config;
        this.store = store;
        embedding = config.models().embedding();
        rerank = config.models().rerank();
        var builder = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(config.connectTimeoutSeconds()));
        if (config.proxy() != null && config.proxy().enabled())
            builder.proxy(ProxySelector.of(new InetSocketAddress(config.proxy().host(), config.proxy().port())));
        client = builder.build();
    }

    private static String family(String name) {
        if (name.equals("TJAGI/Qwen3-Embedding")) return "Qwen3-Embedding-4B";
        return name.substring(name.lastIndexOf('/') + 1);
    }

    String model() {
        return embedding;
    }

    boolean available() {
        return embedding != null && !embedding.isBlank();
    }

    private <T> T request(String group, String route, String primary, String fallback, JsonObject body, int seconds,
                          String kind, Function<JsonObject, T> parse) throws InterruptedException {
        String base = config.endpoint().replaceAll("/+$", "");
        if (base.endsWith("/v1") && route.startsWith("/v1/")) route = route.substring(3);
        var uri = URI.create(base + "/" + route.replaceFirst("^/+", ""));
        for (String name : new String[]{primary, fallback}) {
            if (name == null || name.isBlank() || cooldown.getOrDefault(name, 0L) > System.currentTimeMillis())
                continue;
            if (!store.enabled(group)) return null;
            body.addProperty("model", name);
            var req = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofSeconds(seconds))
                    .header("Authorization", "Bearer " + config.apiKey())
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
                    .build();
            try {
                var response = client.send(req, HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() / 100 != 2) throw new IOException("HTTP " + response.statusCode());
                var data = JsonParser.parseString(response.body()).getAsJsonObject();
                int tokens = 0;
                if (data.has("usage") && data.get("usage").isJsonObject()) {
                    var usage = data.getAsJsonObject("usage");
                    if (usage.has("total_tokens") && usage.get("total_tokens").isJsonPrimitive())
                        tokens = usage.get("total_tokens").getAsInt();
                }
                try {
                    store.usage(group, kind, tokens);
                } catch (java.sql.SQLException e) {
                    LogManager.getLogger().warn("Cannot persist retrieval usage", e);
                }
                return parse.apply(data);
            } catch (IOException | RuntimeException e) {
                cooldown.put(name, System.currentTimeMillis() + 30000);
                LogManager.getLogger().warn("Retrieval model {} failed ({}), cooling down 30s", name,
                        e instanceof IOException ? e.getMessage() : e.getClass().getSimpleName());
            }
        }
        return null;
    }

    float[][] embed(String group, List<String> texts) throws InterruptedException {
        if (!available()) return null;
        var body = new JsonObject();
        var input = new JsonArray();
        texts.forEach(input::add);
        body.add("input", input);
        String fallback = config.memory().fallbackEmbedding();
        if (fallback != null && !family(embedding).equals(family(fallback))) fallback = null;
        return request(group, config.modelRoutes().embedding(), embedding, fallback, body,
                config.memory().embeddingTimeoutSeconds(), "embedding", data -> {
                    String family = family(embedding);
                    if (family.startsWith("Qwen3-Embedding-") && data.has("model")
                            && !family.equals(family(data.get("model").getAsString())))
                        throw new IllegalArgumentException();
                    int dim = switch (family) {
                        case "Qwen3-Embedding-4B" -> 2560;
                        case "Qwen3-Embedding-8B" -> 4096;
                        case "Qwen3-Embedding-0.6B" -> 1024;
                        default -> 0;
                    };
                    var rows = data.getAsJsonArray("data");
                    if (rows.size() != texts.size()) throw new IllegalArgumentException();
                    float[][] vectors = new float[rows.size()][];
                    for (var row : rows) {
                        var o = row.getAsJsonObject();
                        int index = o.get("index").getAsInt();
                        var values = o.getAsJsonArray("embedding");
                        if (dim == 0) dim = values.size();
                        if (vectors[index] != null || values.size() != dim) throw new IllegalArgumentException();
                        var v = new float[dim];
                        double norm = 0;
                        for (int i = 0; i < dim; i++) {
                            v[i] = values.get(i).getAsFloat();
                            norm += (double) v[i] * v[i];
                        }
                        if (!Double.isFinite(norm) || norm == 0) throw new IllegalArgumentException();
                        norm = Math.sqrt(norm);
                        for (int i = 0; i < dim; i++) v[i] /= norm;
                        vectors[index] = v;
                    }
                    return vectors;
                });
    }

    List<MemoryStore.Hit> rank(String group, String query, List<MemoryStore.Hit> hits, int limit, boolean auto)
            throws InterruptedException {
        var m = config.memory();
        if ((hits.size() > 1 || auto && !hits.isEmpty()) && m.rerankEnabled() && rerank != null && !rerank.isBlank()
                && !query.isBlank()) {
            var body = new JsonObject();
            body.addProperty("query", query);
            var docs = new JsonArray();
            for (var h : hits) {
                String text = h.text();
                int end = Math.min(text.length(), Math.max(512, m.chunkMaxChars()));
                if (Character.isHighSurrogate(text.charAt(end - 1))) end--;
                docs.add(text.substring(0, end));
            }
            body.add("documents", docs);
            body.addProperty("top_n", Math.min(limit, hits.size()));
            var result = request(group, config.modelRoutes().rerank(), rerank, m.fallbackRerank(), body,
                    m.rerankTimeoutSeconds(), "rerank", data -> {
                        var ranked = new ArrayList<MemoryStore.Hit>();
                        var results = data.getAsJsonArray("results");
                        if (results.isEmpty()) throw new IllegalArgumentException();
                        for (var row : results) {
                            if (auto && row.getAsJsonObject().get("relevance_score").getAsDouble() < 0.15) continue;
                            var hit = hits.get(row.getAsJsonObject().get("index").getAsInt());
                            if (!ranked.contains(hit)) ranked.add(hit);
                            if (ranked.size() == limit) break;
                        }
                        return ranked;
                    });
            if (result != null) return result;
        }
        if (auto)
            return hits.stream().filter(h -> h.similarity() >= 0.45 || h.text().contains(query)).limit(limit).toList();
        return hits.subList(0, Math.min(limit, hits.size()));
    }

    public void close() {
        client.shutdownNow();
    }
}
