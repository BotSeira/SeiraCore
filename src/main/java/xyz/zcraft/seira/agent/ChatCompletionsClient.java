package xyz.zcraft.seira.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jetbrains.annotations.NotNull;
import xyz.zcraft.seira.config.AgentConfig;
import xyz.zcraft.seira.config.LLMSettings;

import java.io.*;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

public final class ChatCompletionsClient {
    private static final ScheduledThreadPoolExecutor READ_TIMEOUTS =
            new ScheduledThreadPoolExecutor(1, Thread.ofPlatform().daemon().name("chat-timeout").factory());
    private static final Logger requestLogger = LogManager.getLogger("AgentRequestsLogger");

    static {
        READ_TIMEOUTS.setRemoveOnCancelPolicy(true);
    }

    private final HttpClient client;
    private final URI endpoint;
    private final String apiKey;
    private final Duration firstResponseTimeout;
    private final Duration streamIdleTimeout;
    private volatile ModelSelection selection;
    private volatile boolean requestUsage = true;

    public ChatCompletionsClient(AgentConfig config) {
        this.endpoint = URI.create(config.endpoint().replaceAll("/+$", "") + "/chat/completions");
        this.apiKey = config.apiKey();
        reloadModels(config);
        this.firstResponseTimeout = Duration.ofSeconds(config.firstResponseTimeoutSeconds());
        this.streamIdleTimeout = Duration.ofSeconds(config.streamIdleTimeoutSeconds());
        final ProxySelector proxySelector = config.proxy().enabled()
                ? ProxySelector.of(new InetSocketAddress(config.proxy().host(), config.proxy().port()))
                : ProxySelector.getDefault();
        this.client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(config.connectTimeoutSeconds()))
                .proxy(proxySelector).build();
    }

    private InputStream withReadTimeout(InputStream stream, Timing timing, boolean streaming) {
        return new FilterInputStream(stream) {
            @Override
            public int read(byte @NotNull [] buffer, int offset, int length) throws IOException {
                boolean first = timing.firstResponseMs == null;
                long remaining = first ? firstResponseTimeout.toNanos() - timing.elapsed() : streamIdleTimeout.toNanos();
                if (remaining <= 0) throw firstTimeout(null);
                var waiting = new AtomicBoolean(true);
                var deadline = READ_TIMEOUTS.schedule(() -> {
                    if (!waiting.getAndSet(false)) return;
                    try {
                        stream.close();
                    } catch (IOException ignored) {
                    }
                }, remaining, TimeUnit.NANOSECONDS);

                try {
                    int count = super.read(buffer, offset, length);
                    if (waiting.getAndSet(false)) {
                        if (count > 0 && !streaming) timing.received();
                        return count;
                    }
                } catch (IOException error) {
                    if (waiting.getAndSet(false)) throw error;
                    throw readTimeout(error);
                } finally {
                    deadline.cancel(false);
                }
                throw readTimeout(null);
            }

            private HttpTimeoutException readTimeout(IOException cause) {
                if (timing.firstResponseMs == null) return firstTimeout(cause);
                var error = new HttpTimeoutException("Chat Completions stream received no data for " + streamIdleTimeout.toSeconds() + "s");
                error.initCause(cause);
                return error;
            }
        };
    }

    private HttpTimeoutException firstTimeout(Throwable cause) {
        var error = new HttpTimeoutException("Chat Completions received no first response within "
                + firstResponseTimeout.toSeconds() + "s");
        error.initCause(cause);
        return error;
    }

    String summarize(ModelSelection model, String prompt, String source, UUID session) throws IOException, InterruptedException {
        String name = model.models().compact();
        if (name == null || name.isBlank()) name = model.models().chat();
        return request(name, prompt, List.of(AgentInput.message("user", source)), new JsonArray(),
                null, model.context().summaryMaxTokens(), ignored -> {
                }, session).text();
    }

    private static String readBody(BufferedReader reader) throws IOException {
        var body = new StringBuilder();
        String line;
        while ((line = reader.readLine()) != null) body.append(line);
        return body.toString();
    }

    private static String string(JsonObject object, String key) {
        return object.has(key) && !object.get(key).isJsonNull() ? object.get(key).getAsString() : "";
    }

    ModelSelection selection() {
        return selection;
    }

    void reloadModels(AgentConfig config) {
        selection = new ModelSelection(config.models(), config.modelRoutes(), config.context(), config.settings());
    }

    Response create(ModelSelection model, String instructions, List<JsonObject> input, JsonArray tools,
                    Consumer<String> onMessage, UUID sessionUuid) throws IOException, InterruptedException {
        return request(model.models().chat(), instructions, input, tools, model.settings(), model.outputLimit(),
                onMessage, sessionUuid);
    }

    private Response request(String model, String instructions, List<JsonObject> input, JsonArray tools,
                             LLMSettings settings, Integer outputLimit, Consumer<String> onMessage,
                             UUID sessionUuid) throws IOException, InterruptedException {
        boolean usage = requestUsage;
        try {
            return request(model, instructions, input, tools, settings, outputLimit, onMessage, sessionUuid, usage);
        } catch (ResponseException e) {
            if (!usage || !e.getMessage().startsWith("Chat Completions HTTP 4") || !e.getMessage().contains("stream_options"))
                throw e;
            requestUsage = false;
            return request(model, instructions, input, tools, settings, outputLimit, onMessage, sessionUuid, false);
        }
    }

    private Response request(String model, String instructions, List<JsonObject> input, JsonArray tools,
                             LLMSettings settings, Integer outputLimit, Consumer<String> onMessage,
                             UUID sessionUuid, boolean usage) throws IOException, InterruptedException {
        var messages = new JsonArray();
        messages.add(AgentInput.message("system", instructions));
        input.forEach(messages::add);
        JsonObject body = new JsonObject();
        body.addProperty("model", model);
        body.addProperty("stream", true);
        body.add("messages", messages);
        if (!tools.isEmpty()) body.add("tools", tools);

        if (usage) {
            var options = new JsonObject();
            options.addProperty("include_usage", true);
            body.add("stream_options", options);
        }
        if (outputLimit != null) body.addProperty("max_completion_tokens", outputLimit);
        if (settings != null) {
            if (settings.temperature() != null) body.addProperty("temperature", settings.temperature());
            if (settings.topP() != null) body.addProperty("top_p", settings.topP());
            if (settings.reasoningEffort() != null) body.addProperty("reasoning_effort", settings.reasoningEffort());
            if (settings.textVerbosity() != null) body.addProperty("verbosity", settings.textVerbosity());
        }

        UUID requestUuid = UUID.randomUUID();
        requestLogger.debug("SESSION {} REQUEST {} model={} messages={} tools={}", sessionUuid, requestUuid,
                model, input.size(), tools.size());

        HttpRequest request = HttpRequest.newBuilder(endpoint)
                .header("Authorization", "Bearer " + apiKey)
                .header("Content-Type", "application/json")
                .header("Accept", "text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString())).build();

        var timing = new Timing();
        var output = new Output(onMessage, timing);
        String status = "failed";
        try {
            var result = exchange(request, timing, output, usage);
            status = "ok";
            return result;
        } catch (HttpConnectTimeoutException e) {
            status = "connect_timeout";
            throw e;
        } catch (HttpTimeoutException e) {
            status = timing.firstResponseMs == null ? "first_response_timeout" : "stream_idle_timeout";
            throw e;
        } finally {
            requestLogger.debug("SESSION {} REQUEST {} status={} headersMs={} firstResponseMs={} elapsedMs={} {}",
                    sessionUuid, requestUuid, status, timing.headersMs, timing.firstResponseMs,
                    TimeUnit.NANOSECONDS.toMillis(timing.elapsed()), output.usage);
        }
    }

    private Response exchange(HttpRequest request, Timing timing, Output output, boolean usage)
            throws IOException, InterruptedException {
        var pending = client.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream());
        HttpResponse<InputStream> response;
        try {
            response = pending.get(firstResponseTimeout.toNanos() - timing.elapsed(), TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            pending.cancel(true);
            throw firstTimeout(e);
        } catch (InterruptedException e) {
            pending.cancel(true);
            throw e;
        } catch (ExecutionException e) {
            if (e.getCause() instanceof IOException io) throw io;
            throw new IOException("Chat Completions request failed", e.getCause());
        }
        timing.headersMs = TimeUnit.NANOSECONDS.toMillis(timing.elapsed());
        boolean success = response.statusCode() / 100 == 2;
        boolean streaming = success && !response.headers().firstValue("Content-Type").orElse("").contains("application/json");
        var stream = withReadTimeout(response.body(), timing, streaming);
        try (var reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            if (!success) {
                throw new ResponseException("Chat Completions HTTP " + response.statusCode() + " " + readBody(reader));
            }
            if (!streaming) {
                output.accept(JsonParser.parseString(readBody(reader)).getAsJsonObject());
                return output.finish();
            }
            String line;
            while ((line = reader.readLine()) != null) {
                if (!line.startsWith("data:")) continue;
                String data = line.substring(5).strip();
                if (data.equals("[DONE]")) return output.finish();
                if (data.isEmpty()) continue;
                timing.received();
                output.accept(JsonParser.parseString(data).getAsJsonObject());
                if (output.finished && (!usage || output.usage.prompt != null)) return output.finish();
            }
            if (output.finished) return output.finish();
            throw new IOException("Chat Completions stream ended without completion");
        }
    }

    private static final class Timing {
        final long start = System.nanoTime();
        Long headersMs;
        Long firstResponseMs;

        long elapsed() {
            return System.nanoTime() - start;
        }

        void received() {
            if (firstResponseMs == null) firstResponseMs = TimeUnit.NANOSECONDS.toMillis(elapsed());
        }
    }

    record ModelSelection(AgentConfig.Models models, AgentConfig.ModelRoutes routes,
                          AgentConfig.Context context, LLMSettings settings) {
        Integer outputLimit() {
            return settings == null ? null : settings.maxOutputTokens();
        }

        int threshold() {
            return context.threshold(outputLimit());
        }
    }

    record ToolCall(String id, String name, String arguments) {
    }

    record RequestStats(Integer prompt, Integer completion, Integer cached, Long firstResponseMs, long elapsedMs) {
        String report() {
            String cache = prompt != null && cached != null && cached <= prompt && prompt > 0
                    ? "%,d（%.2f%%），未命中 %,d".formatted(cached, 100.0 * cached / prompt, prompt - cached)
                    : "未知";
            return """
                    最近一次已保存的对话请求
                    输入 %s，输出 %s tokens
                    缓存命中：%s
                    首次响应 %s，总耗时 %.2f s""".formatted(
                    prompt == null ? "未知" : "%,d".formatted(prompt),
                    completion == null ? "未知" : "%,d".formatted(completion), cache,
                    firstResponseMs == null ? "未知" : "%.2f s".formatted(firstResponseMs / 1000.0), elapsedMs / 1000.0);
        }
    }

    record Response(String text, String reasoning, List<ToolCall> calls, RequestStats stats) {
        int promptTokens() {
            return stats.prompt() == null ? 0 : stats.prompt();
        }

        JsonObject message() {
            var message = AgentInput.message("assistant", text);
            if (!calls.isEmpty()) {
                if (!reasoning.isEmpty()) message.addProperty("reasoning_content", reasoning);
                var items = new JsonArray();
                for (var call : calls) {
                    var item = new JsonObject();
                    item.addProperty("id", call.id());
                    item.addProperty("type", "function");
                    var function = new JsonObject();
                    function.addProperty("name", call.name());
                    function.addProperty("arguments", call.arguments());
                    item.add("function", function);
                    items.add(item);
                }
                message.add("tool_calls", items);
            }
            return message;
        }
    }

    static final class ResponseException extends IOException {
        ResponseException(String message) {
            super(message);
        }

        boolean contextExceeded() {
            String detail = getMessage().toLowerCase(java.util.Locale.ROOT);
            return detail.contains("context_length_exceeded") || detail.contains("maximum context length")
                    || detail.contains("context window") || detail.contains("prompt is too long")
                    || detail.contains("context length exceeded")
                    || detail.contains("context_length_error") || detail.contains("input is too long");
        }
    }

    private static final class PartialCall {
        final StringBuilder name = new StringBuilder();
        final StringBuilder arguments = new StringBuilder();
        String id = "";
    }

    static final class Usage {
        private Integer prompt;
        private Integer completion;
        private Integer total;
        private Integer cached;
        private Integer missed;

        private static Integer count(JsonObject json, String key, Integer previous) {
            var value = json.get(key);
            if (value == null || !value.isJsonPrimitive()) return previous;
            try {
                int n = Integer.parseInt(value.getAsString());
                return n >= 0 ? n : previous;
            } catch (NumberFormatException ignored) {
                return previous;
            }
        }

        void update(JsonObject json) {
            prompt = count(json, "prompt_tokens", prompt);
            completion = count(json, "completion_tokens", completion);
            total = count(json, "total_tokens", total);
            cached = count(json, "prompt_cache_hit_tokens", cached);
            missed = count(json, "prompt_cache_miss_tokens", missed);
            if (json.has("prompt_tokens_details") && json.get("prompt_tokens_details").isJsonObject())
                cached = count(json.getAsJsonObject("prompt_tokens_details"), "cached_tokens", cached);
        }

        Integer hits() {
            if (cached == null && prompt != null && missed != null && missed <= prompt) return prompt - missed;
            return cached;
        }

        @Override
        public String toString() {
            Integer hits = hits();
            Integer sum = total;
            if (sum == null && prompt != null && completion != null) sum = prompt + completion;
            String rate = prompt != null && prompt > 0 && hits != null && hits <= prompt
                    ? String.format(Locale.ROOT, "%.2f%%", 100.0 * hits / prompt) : "n/a";
            return "promptTokens=" + prompt + " completionTokens=" + completion + " totalTokens=" + sum
                    + " cachedTokens=" + hits + " cacheHitRate=" + rate;
        }
    }

    static final class Output {
        private final MessageBuffer messages;
        private final StringBuilder text = new StringBuilder();
        private final StringBuilder reasoning = new StringBuilder();
        private final TreeMap<Integer, PartialCall> calls = new TreeMap<>();
        private boolean finished;
        final Usage usage = new Usage();

        private final Timing timing;

        Output(Consumer<String> listener, Timing timing) {
            this.timing = timing;
            messages = new MessageBuffer(listener);
        }

        void accept(JsonObject event) throws IOException {
            if (event.has("error") && !event.get("error").isJsonNull()) throw new ResponseException(event.toString());
            if (event.has("usage") && event.get("usage").isJsonObject()) {
                usage.update(event.getAsJsonObject("usage"));
            }
            var choices = event.getAsJsonArray("choices");
            if (choices == null || choices.isEmpty()) return;
            var choice = choices.get(0).getAsJsonObject();
            String reason = string(choice, "finish_reason");
            if (!reason.isEmpty()) {
                if (!reason.equals("stop") && !reason.equals("tool_calls"))
                    throw new IOException("Chat Completions interrupted: " + reason);
                finished = true;
            }
            var part = choice.get(choice.has("delta") ? "delta" : "message");
            if (part == null || part.isJsonNull()) return;
            var delta = part.getAsJsonObject();
            String content = string(delta, "content") + string(delta, "refusal");
            text.append(content);
            messages.append(content);
            reasoning.append(string(delta, "reasoning_content"));
            if (!delta.has("tool_calls") || delta.get("tool_calls").isJsonNull()) return;
            int position = 0;
            for (var element : delta.getAsJsonArray("tool_calls")) {
                var item = element.getAsJsonObject();
                int index = item.has("index") ? item.get("index").getAsInt() : position;
                position++;
                var call = calls.computeIfAbsent(index, ignored -> new PartialCall());
                if (!string(item, "id").isEmpty()) call.id = string(item, "id");
                if (item.has("function")) {
                    var function = item.getAsJsonObject("function");
                    call.name.append(string(function, "name"));
                    call.arguments.append(string(function, "arguments"));
                }
            }
        }

        Response finish() throws IOException {
            var result = new ArrayList<ToolCall>();
            var ids = new java.util.HashSet<String>();
            for (var call : calls.values()) {
                if (call.id.isBlank() || call.name.isEmpty() || !ids.add(call.id))
                    throw new IOException("Missing or duplicate tool call");
                result.add(new ToolCall(call.id, call.name.toString(), call.arguments.isEmpty() ? "{}" : call.arguments.toString()));
            }
            if (result.isEmpty() && text.toString().isBlank()) throw new IOException("Empty chat completion");
            messages.finish();
            var stats = new RequestStats(usage.prompt, usage.completion, usage.hits(), timing.firstResponseMs,
                    TimeUnit.NANOSECONDS.toMillis(timing.elapsed()));
            return new Response(text.toString(), reasoning.toString(), List.copyOf(result), stats);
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
