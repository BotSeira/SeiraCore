package xyz.zcraft.seira.agent;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jetbrains.annotations.NotNull;
import xyz.zcraft.seira.config.AgentConfig;

import java.io.*;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

public final class ResponsesClient {
    private static final ScheduledThreadPoolExecutor READ_TIMEOUTS =
            new ScheduledThreadPoolExecutor(1, Thread.ofPlatform().daemon().name("responses-timeout").factory());
    private static final Logger requestLogger = LogManager.getLogger("AgentRequestsLogger");
    private static final Logger agentLogger = LogManager.getLogger("AgentLogger");

    static {
        READ_TIMEOUTS.setRemoveOnCancelPolicy(true);
    }

    private HttpClient CLIENT;
    private URI endpoint;
    private String apiKey;
    private volatile ModelSelection selection;
    private Duration timeout;
    private AgentConfig config;

    public ResponsesClient(AgentConfig config) {
        this.config = config;
        this.endpoint = URI.create(config.endpoint().replaceAll("/+$", "") + "/responses");
        this.apiKey = config.apiKey();
        reloadModels(config);
        this.timeout = Duration.ofSeconds(config.timeoutSeconds());
        final ProxySelector proxySelector = config.proxy().enabled()
                ? ProxySelector.of(new InetSocketAddress(config.proxy().host(), config.proxy().port()))
                : ProxySelector.getDefault();
        this.CLIENT = HttpClient.newBuilder().connectTimeout(timeout).proxy(proxySelector).build();
    }

    private static Response decodeResponse(JsonObject response) {
        var output = new ArrayList<OutputItem>();
        for (var value : response.getAsJsonArray("output")) {
            var item = value.getAsJsonObject();
            String type = item.get("type").getAsString();
            boolean reasoning = type.equals("reasoning");
            boolean replayable = type.equals("message") || type.equals("function_call")
                    || (reasoning && item.has("encrypted_content") && !item.get("encrypted_content").isJsonNull());
            ToolCall call = null;
            if (type.equals("function_call")) {
                call = new ToolCall(item.get("call_id").getAsString(),
                        item.get("name").getAsString(), item.get("arguments"));
            }
            output.add(new OutputItem(replayable ? item : null, reasoning ? null : textHistory(item), call));
        }
        return new Response(response.get("id").getAsString(), List.copyOf(output));
    }

    private static AgentInput.Text textHistory(JsonObject item) {
        var text = new StringBuilder();
        if (item.has("content")) {
            if (item.get("content").isJsonArray()) {
                for (var part : item.getAsJsonArray("content")) {
                    var content = part.getAsJsonObject();
                    if (content.has("text")) text.append(content.get("text").getAsString()).append('\n');
                    else if (content.has("image_url")) text.append(AgentInput.OMITTED_HISTORY_IMAGE).append('\n');
                }
            } else {
                text.append(item.get("content").getAsString());
            }
        }
        String content = text.substring(0, Math.min(text.length(), AgentInput.MAX_HISTORY_TEXT_LENGTH));
        if (content.isBlank()) return null;
        String role = item.has("role") && "assistant".equals(item.get("role").getAsString()) ? "assistant" : "user";
        return new AgentInput.Text(role, content);
    }

    private static InputStream withReadTimeout(InputStream stream, Duration timeout) {
        return new FilterInputStream(stream) {
            @Override
            public int read(byte @NotNull [] buffer, int offset, int length) throws IOException {
                var waiting = new AtomicBoolean(true);
                var deadline = READ_TIMEOUTS.schedule(() -> {
                    if (!waiting.getAndSet(false)) return;
                    try {
                        stream.close();
                    } catch (IOException ignored) {
                    }
                }, timeout.toMillis(), TimeUnit.MILLISECONDS);

                try {
                    int count = super.read(buffer, offset, length);
                    if (waiting.getAndSet(false)) return count;
                } catch (IOException error) {
                    if (waiting.getAndSet(false)) throw error;
                    throw readTimeout(error);
                } finally {
                    deadline.cancel(false);
                }
                throw readTimeout(null);
            }

            private HttpTimeoutException readTimeout(IOException cause) {
                var error = new HttpTimeoutException("Responses stream received no data for " + timeout.toSeconds() + "s");
                error.initCause(cause);
                return error;
            }
        };
    }

    ModelSelection selection() {
        return selection;
    }

    void reloadModels(AgentConfig config) {
        selection = new ModelSelection(config.models(), config.modelRoutes());
    }

    public void reloadConfig(AgentConfig config) {
        this.config = config;
        this.endpoint = URI.create(config.endpoint().replaceAll("/+$", "") + "/responses");
        this.apiKey = config.apiKey();
        reloadModels(config);
        this.timeout = Duration.ofSeconds(config.timeoutSeconds());
        final ProxySelector proxySelector = config.proxy().enabled()
                ? ProxySelector.of(new InetSocketAddress(config.proxy().host(), config.proxy().port()))
                : ProxySelector.getDefault();

        this.CLIENT.close();

        this.CLIENT = HttpClient.newBuilder().connectTimeout(timeout).proxy(proxySelector).build();
    }

    Response create(
            String previousId, String instructions, List<AgentInput> input, Map<String, ToolRegistry.Tool> tools,
            Consumer<String> onMessage, UUID sessionUuid
    ) throws Exception {
        JsonObject body = new JsonObject();
        body.addProperty("model", selection.models().chat());
        body.addProperty("instructions", instructions);
        body.addProperty("stream", true);
        body.addProperty("store", true);
        body.add("input", AgentInput.requestItems(input));
        body.add("tools", ToolRegistry.definitions(tools));
        if (previousId != null) {
            body.addProperty("previous_response_id", previousId);
        }

        if (config.settings().temperature() != null) {
            body.addProperty("temperature", config.settings().temperature());
        }
        if (config.settings().topP() != null) {
            body.addProperty("top_p", config.settings().topP());
        }
        if (config.settings().maxOutputTokens() != null) {
            body.addProperty("max_output_tokens", config.settings().maxOutputTokens());
        }

        if (config.settings().reasoningEffort() != null) {
            JsonObject reasoning = new JsonObject();
            reasoning.addProperty("effort", config.settings().reasoningEffort());
            body.add("reasoning", reasoning);
        }
        if (config.settings().textVerbosity() != null) {
            JsonObject text = new JsonObject();
            text.addProperty("verbosity", config.settings().textVerbosity());
            body.add("text", text);
        }

        body.add("context_management", JsonParser.parseString("""
                [
                  {
                    "type": "compaction",
                    "compact_threshold": 750000
                  }
                ]
                """));

        UUID requestUuid = UUID.randomUUID();
        final JsonObject cpy = body.deepCopy();
        if (cpy.has("instructions") && cpy.get("instructions").isJsonPrimitive()) {
            cpy.remove("instructions");
            cpy.addProperty("instructions", "...");
        }
        agentLogger.debug("Session {} sending request {}", sessionUuid, requestUuid);
        requestLogger.debug("SESSION {} REQUEST {} BODY {}", sessionUuid, requestUuid, cpy);

        HttpRequest request = HttpRequest.newBuilder(endpoint).timeout(timeout)
                .header("Authorization", "Bearer " + apiKey)
                .header("Content-Type", "application/json")
                .header("Accept", "text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString())).build();

        var pending = CLIENT.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream());
        HttpResponse<InputStream> response;

        try {
            response = pending.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            pending.cancel(true);
            if (e instanceof TimeoutException
                    || (e instanceof ExecutionException failure && failure.getCause() instanceof HttpTimeoutException)) {
                var error = new HttpTimeoutException("Responses gateway did not send HTTP headers within " + timeout.toSeconds() + "s");
                error.initCause(e);
                throw error;
            }
            throw e;
        }

        try (var stream = response.body()) {
            if (response.statusCode() / 100 != 2) {
                String line = "";
                try (var reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                    line = reader.lines().collect(java.util.stream.Collectors.joining("\n"));
                } catch (IOException _) {
                }
                agentLogger.error("Responses HTTP status {}, {}", response.statusCode(), line);
                JsonObject details;
                try {
                    details = JsonParser.parseString(line).getAsJsonObject();
                } catch (RuntimeException ignored) {
                    details = new JsonObject();
                }
                throw new ResponseException("Responses HTTP status " + response.statusCode() + ", " + line, response.statusCode(), details);
            }

            try (var reader = new BufferedReader(new InputStreamReader(withReadTimeout(stream, timeout), StandardCharsets.UTF_8))) {
                var messages = new MessageBuffer(onMessage);
                StringBuilder data = new StringBuilder();
                String line;

                while ((line = reader.readLine()) != null) {
                    if (line.startsWith("data:")) {
                        if (!data.isEmpty()) data.append('\n');
                        data.append(line.substring(5).stripLeading());
//                        if (data.length() > 4_000_000) throw new IOException("Responses event too large");
                    } else if (line.isEmpty() && !data.isEmpty()) {
                        String payload = data.toString();
                        data.setLength(0);
                        if (payload.equals("[DONE]")) break;

                        JsonObject event = JsonParser.parseString(payload).getAsJsonObject();
                        String type = event.get("type").getAsString();

                        final JsonObject cpyEvent = event.deepCopy();
                        if (cpyEvent.has("response") && cpyEvent.get("response").isJsonObject()) {
                            final JsonObject obj1 = cpyEvent.get("response").getAsJsonObject();
                            if (obj1.has("instructions") && obj1.get("instructions").isJsonPrimitive()) {
                                obj1.remove("instructions");
                                obj1.addProperty("instructions", "...");
                            }
                        }

                        requestLogger.debug("SESSION {} REQUEST {} EVENT {}", sessionUuid, requestUuid, cpyEvent);
                        agentLogger.debug("Session {} receiving event {}", sessionUuid, requestUuid);

                        switch (type) {
                            case "response.output_text.delta", "response.refusal.delta" ->
                                    messages.append(event.get("delta").getAsString());
                            case "response.completed" -> {
                                messages.finish();
                                var result = event.getAsJsonObject("response");
                                requestLogger.debug("SESSION {} RESPONSE {}", sessionUuid, result);
                                return decodeResponse(result);
                            }
                            case "response.failed", "response.incomplete", "error" ->
                                    throw new ResponseException("Responses request did not complete: " + event, response.statusCode(), event);
                        }
                    }
                }

                throw new IOException("Responses stream ended without completion");
            }
        }
    }

    record ModelSelection(AgentConfig.Models models, AgentConfig.ModelRoutes routes) {
    }

    record Response(String id, List<OutputItem> output) {
    }

    // Keep the original provider fields for replay after a response chain is lost.
    record OutputItem(JsonObject payload, AgentInput.Text history, ToolCall call) implements AgentInput {
        boolean replayable() {
            return payload != null;
        }
    }

    record ToolCall(String id, String name, JsonElement arguments) {
    }

    static final class ResponseException extends IOException {
        private final String code;
        private final int statusCode;
        private final String detail;

        ResponseException(String message, int statusCode, JsonObject event) {
            super(message);
            this.statusCode = statusCode;
            this.detail = event.toString();
            JsonObject details = event;
            if (details.has("response") && details.get("response").isJsonObject())
                details = details.getAsJsonObject("response");
            if (details.has("error") && details.get("error").isJsonObject())
                details = details.getAsJsonObject("error");
            code = details.has("code") && details.get("code").isJsonPrimitive()
                    ? details.get("code").getAsString() : null;
        }

        boolean previousResponseMissing() {
            return "previous_response_not_found".equals(code)
                    || (statusCode == 404 && detail.contains("previous_response_id"));
        }
    }

    static final class MessageBuffer {
        private static final String SEPARATOR = "\n\n---\n\n";
        private final StringBuilder pending = new StringBuilder();
        private final Consumer<String> send;

        MessageBuffer(Consumer<String> send) {
            this.send = send;
        }

        void append(String delta) {
            pending.append(delta);
            int boundary;
            while ((boundary = pending.indexOf(SEPARATOR)) >= 0) {
                String message = pending.substring(0, boundary);
                if (!message.isBlank()) send.accept(message);
                pending.delete(0, boundary + SEPARATOR.length());
            }
        }

        void finish() {
            if (!pending.toString().isBlank()) send.accept(pending.toString());
            pending.setLength(0);
        }
    }
}
