package xyz.zcraft.seira.agent;

import com.google.gson.*;
import lombok.Getter;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import xyz.zcraft.seira.bot.data.FileUploader;
import xyz.zcraft.seira.bot.data.msg.Button;
import xyz.zcraft.seira.bot.data.msg.PendingMessage;
import xyz.zcraft.seira.services.CosService;
import xyz.zcraft.seira.util.TokenManager;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;

public final class ToolRegistry implements AutoCloseable {
    private static final Logger requestLogger = LogManager.getLogger("AgentRequestsLogger");
    private static final Logger agentLogger = LogManager.getLogger("AgentLogger");
    @Getter
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final Predicate<String> administrator;
    private final Predicate<String> conversationAllowed;
    private final ConcurrentHashMap<String, Approval> approvals = new ConcurrentHashMap<>();
    @Getter
    private final TokenManager tokenManager;
    @Getter
    private final FileUploader fileUploader;
    @Getter
    private final Function<String, String> avatarProvider;
    @Getter
    private final CosService cosService;
    private volatile Map<String, Tool> tools = Map.of();
    private Set<String> configuredNames = Set.of();

    public ToolRegistry(Predicate<String> administrator, Predicate<String> conversationAllowed,
                        TokenManager tokenManager, FileUploader fileUploader, Function<String, String> avatarProvider,
                        CosService cosService) {
        this.administrator = administrator;
        this.conversationAllowed = conversationAllowed;
        this.tokenManager = tokenManager;
        this.fileUploader = fileUploader;
        this.avatarProvider = avatarProvider;
        this.cosService = cosService;
    }

    public static JsonArray definitions(Map<String, Tool> snapshot) {
        var result = new JsonArray();

        snapshot.values().forEach(tool -> {
            var spec = new JsonObject();
            var wrapper = new JsonObject();
            wrapper.addProperty("type", "function");
            spec.addProperty("name", tool.name());
            spec.addProperty("description", tool.description());
            spec.add("parameters", tool.parameters());
            wrapper.add("function", spec);
            result.add(wrapper);
        });

        return result;
    }

    private static JsonObject error(String code) {
        var error = new JsonObject();
        error.addProperty("success", false);
        error.addProperty("error", code);
        return error;
    }

    private static JsonObject error(String code, String detail) {
        var error = new JsonObject();
        error.addProperty("success", false);
        error.addProperty("error", code);
        error.addProperty("detail", detail);
        return error;
    }

    private boolean permits(Tool tool, ToolContext toolContext) {
        return conversationAllowed.test(toolContext.conversationId())
                && tool.permits(toolContext)
                && (!tool.adminOnly() || !toolContext.participants().isEmpty() && toolContext.participants().stream().allMatch(administrator));
    }

    public boolean decide(String token, String group, String user, boolean accept) {
        Approval approval = approvals.get(token);
        return administrator.test(user)
                && approval != null
                && approval.group().equals(group)
                && approval.decision().complete(accept);
    }

    private boolean confirm(Tool tool, JsonObject arguments, ToolContext toolContext) throws Exception {
        String token = UUID.randomUUID().toString();
        Approval approval = new Approval(toolContext.conversationId(), new CompletableFuture<>());
        approvals.put(token, approval);

        try {
            String preview = arguments.toString().replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
            if (preview.length() > 3000) throw new IllegalArgumentException("Confirmation preview too large");

            final PendingMessage t = PendingMessage.ofMarkdownRaw("工具 " + tool.name() + " 请求执行，参数：\n```\n" + preview
                            + "\n```\n根据配置，此操作需要管理员批准喵。\n请管理员在两分钟内进行授权",
                    Button.keyboard(
                            Button.command(1, "拒绝", "/ai deny " + token),
                            Button.command(2, "批准", "/ai confirm " + token)
                    ));
            toolContext.notice().accept(t);

            return approval.decision().get(120, TimeUnit.SECONDS);
        } finally {
            approvals.remove(token);
        }
    }

    public synchronized void register(Tool tool) {
        if (tools.containsKey(tool.name())) throw new IllegalArgumentException("Duplicate tool: " + tool.name());

        var next = new LinkedHashMap<>(tools);
        next.put(tool.name(), tool);
        tools = Collections.unmodifiableMap(next);
    }

    public synchronized void replaceConfigured(List<Tool> replacements) {
        var next = new LinkedHashMap<>(tools);
        configuredNames.forEach(next::remove);

        var names = new HashSet<String>();
        for (Tool tool : replacements) {
            if (next.putIfAbsent(tool.name(), tool) != null)
                throw new IllegalArgumentException("Duplicate tool: " + tool.name());
            names.add(tool.name());
        }

        configuredNames = Set.copyOf(names);
        tools = Collections.unmodifiableMap(next);
    }

    public Map<String, Tool> snapshot(ToolContext toolContext) {
        var result = new LinkedHashMap<String, Tool>();
        tools.forEach((name, tool) -> {
            if (permits(tool, toolContext)) {
                result.put(name, tool);
            }
        });
        return Collections.unmodifiableMap(result);
    }

    private static boolean privateTool(String name) {
        return name.endsWith("_memory") || name.equals("search_chat_history") || name.equals("get_message_context");
    }

    AgentInput.ToolResult execute(ChatCompletionsClient.ToolCall call, Map<String, Tool> snapshot,
                                  ToolContext toolContext, UUID sessionUuid) {
        AgentInput.ToolResult result;
        long started = System.nanoTime();
        Future<AgentInput.ToolResult> task = null;

        final UUID uuid = UUID.randomUUID();

        try {
            requestLogger.debug("SESSION {} TOOL_CALL {} BODY {}", sessionUuid, uuid, privateTool(call.name()) ? call.name() : call);
            agentLogger.debug("Session {} calling tool {}", sessionUuid, uuid);

            String name = call.name();
            Tool tool = snapshot.getOrDefault(name, tools.get(name));
            if (tool == null || !permits(tool, toolContext))
                throw new IllegalArgumentException("Tool not found or not permitted.");

            JsonObject arguments = JsonParser.parseString(call.arguments()).getAsJsonObject();
            ToolArguments.validate(tool.parameters(), arguments);

            if (tool.requiresConfirmation() && !confirm(tool, arguments, toolContext)) {
                return new AgentInput.ToolResult(call.id(), error("CONFIRMATION_DENIED"));
            }

            if (!permits(tool, toolContext)) throw new IllegalArgumentException();

            task = executor.submit(() -> {
                var images = new ArrayList<String>();
                var context = new ToolContext(toolContext.conversationId(), toolContext.participants(),
                        toolContext.aliases(), toolContext.names(), toolContext.notice(), images::add,
                        toolContext.sourceId(), toolContext.groupAdmin());
                JsonElement output = tool.handler().execute(arguments, context);
                return new AgentInput.ToolResult(call.id(), output == null ? JsonNull.INSTANCE : output, List.copyOf(images));
            });
            result = task.get(tool.timeout().toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            result = new AgentInput.ToolResult(call.id(), error("CANCELLED"));
            agentLogger.error("Tool call cancelled", e);
        } catch (TimeoutException e) {
            result = new AgentInput.ToolResult(call.id(), error("TIMEOUT"));
            agentLogger.error("Tool call timed out", e);
        } catch (Exception e) {
            result = new AgentInput.ToolResult(call.id(), error("TOOL_FAILED", e.getMessage()));
            agentLogger.error("Tool call failed", e);
        } finally {
            if (task != null && !task.isDone()) task.cancel(true);
        }

        JsonElement output = result.output();
        requestLogger.debug("SESSION {} TOOL_CALL {} RESULT {}", sessionUuid, uuid, privateTool(call.name()) ? "[omitted]" : output);

        org.apache.logging.log4j.LogManager.getLogger(ToolRegistry.class).info(
                "Agent tool={} conversation={} participants={} durationMs={} error={}",
                call.name(), toolContext.conversationId(), toolContext.participants().size(),
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started),
                output.isJsonObject() && output.getAsJsonObject().has("error"));
        return result;
    }

    @Override
    public void close() {
        approvals.values().forEach(approval -> approval.decision().complete(false));
        executor.shutdownNow();
    }

    @FunctionalInterface
    public interface Handler {
        JsonElement execute(JsonObject arguments, ToolContext toolContext) throws Exception;
    }

    public record ToolContext(
            String conversationId,
            Set<String> participants,
            Map<String, String> aliases,
            Map<String, String> names,
            Consumer<PendingMessage> notice,
            Consumer<String> imageOutput, String sourceId, boolean groupAdmin
    ) {
        ToolContext(String conversationId, Set<String> participants, Map<String, String> aliases,
                    Map<String, String> names, Consumer<PendingMessage> notice) {
            this(conversationId, participants, aliases, names, notice, ignored -> {
            }, null, false);
        }

        public ToolContext {
            participants = Set.copyOf(participants);
            aliases = Map.copyOf(aliases);
            names = Map.copyOf(names);
        }
    }

    public record Tool(
            String name,
            String description,
            JsonObject parameters,
            Set<String> groups,
            Duration timeout,
            Handler handler,
            boolean adminOnly,
            boolean requiresConfirmation
    ) {
        public Tool(String name, String description, JsonObject parameters, Set<String> groups, Duration timeout, Handler handler) {
            this(name, description, parameters, groups, timeout, handler, false, false);
        }

        public Tool {
            if (name == null || !name.matches("[a-zA-Z0-9_-]{1,64}"))
                throw new IllegalArgumentException("Invalid tool name");

            Objects.requireNonNull(description);
            Objects.requireNonNull(handler);

            parameters = Objects.requireNonNull(parameters).deepCopy();
            ToolArguments.checkSchema(parameters);

            groups = groups == null ? Set.of() : Set.copyOf(groups);

            if (timeout == null || timeout.isNegative() || timeout.isZero()) {
                throw new IllegalArgumentException("Tool timeout must be positive");
            }
        }

        @Override
        public JsonObject parameters() {
            return parameters.deepCopy();
        }

        boolean permits(ToolContext toolContext) {
            return groups.isEmpty() || groups.contains(toolContext.conversationId());
        }
    }

    private record Approval(String group, CompletableFuture<Boolean> decision) {
    }
}
