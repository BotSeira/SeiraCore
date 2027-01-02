package xyz.zcraft.seira.agent;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

public final class ConversationStore {
    private static final Gson GSON = new Gson();
    private final Path directory;

    public ConversationStore(Path directory) {
        this.directory = directory;
    }

    private Path file(String id, String extension) {
        return directory.resolve(UUID.nameUUIDFromBytes(id.getBytes(StandardCharsets.UTF_8)) + extension);
    }

    Path journal(String id) {
        return file(id, ".jsonl");
    }

    Saved load(String id) throws IOException {
        Path path = file(id, ".json");
        if (!Files.exists(path)) return new Saved(Map.of(), new ChatContext(null, List.of(), 0, null, 1));

        JsonObject root = JsonParser.parseString(Files.readString(path)).getAsJsonObject();
        if (!id.equals(root.get("conversationId").getAsString()))
            throw new IOException("Conversation identity mismatch");

        Map<String, String> participants = new LinkedHashMap<>();
        root.getAsJsonObject("participants").entrySet().forEach(e -> participants.put(e.getKey(), e.getValue().getAsString()));
        var history = new ArrayList<JsonObject>();
        if (root.has("history")) {
            root.getAsJsonArray("history").forEach(item -> history.add(item.getAsJsonObject()));
        }
        var chat = new ChatContext(root.has("summary") ? root.get("summary").getAsString() : null, history,
                root.has("compactions") ? root.get("compactions").getAsInt() : 0,
                root.has("measuredModel") ? root.get("measuredModel").getAsString() : null,
                root.has("scale") ? root.get("scale").getAsDouble() : 1);
        if (root.has("toolBatches")) chat.toolBatches = root.get("toolBatches").getAsInt();
        if (root.has("summaryChunks")) chat.summaryChunks = root.get("summaryChunks").getAsInt();
        if (root.has("fallbacks")) chat.fallbacks = root.get("fallbacks").getAsInt();
        chat.lastRequest = GSON.fromJson(root.get("lastRequest"), ChatCompletionsClient.RequestStats.class);
        return new Saved(participants, chat);
    }

    void save(String id, Map<String, String> participants, ChatContext chat, List<JsonObject> turn) throws IOException {
        Files.createDirectories(directory);
        Path journal = file(id, ".jsonl");
        long length = Files.exists(journal) ? Files.size(journal) : 0;
        var entries = new StringBuilder();
        if (length == 0 && Files.exists(file(id, ".json"))) {
            var legacy = load(id).chat();
            if (legacy.summary() != null) entries.append(AgentInput.message("user", legacy.summary())).append('\n');
            legacy.history().forEach(item -> entries.append(item).append('\n'));
        }
        turn.forEach(item -> entries.append(ChatContext.archivalMessage(item)).append('\n'));
        try {
            if (!entries.isEmpty())
                Files.writeString(journal, entries, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            saveSnapshot(id, participants, chat);
        } catch (IOException error) {
            if (Files.exists(journal)) {
                try (var channel = FileChannel.open(journal, StandardOpenOption.WRITE)) {
                    channel.truncate(length);
                }
            }
            throw error;
        }
    }

    private void saveSnapshot(String id, Map<String, String> participants, ChatContext chat) throws IOException {
        JsonObject root = new JsonObject();
        root.addProperty("conversationId", id);
        if (chat.summary() != null) root.addProperty("summary", chat.summary());
        root.addProperty("compactions", chat.compactions());
        root.addProperty("toolBatches", chat.toolBatches);
        root.addProperty("summaryChunks", chat.summaryChunks);
        root.addProperty("fallbacks", chat.fallbacks);
        if (chat.lastRequest != null) root.add("lastRequest", GSON.toJsonTree(chat.lastRequest));
        if (chat.measuredModel() != null) {
            root.addProperty("measuredModel", chat.measuredModel());
            root.addProperty("scale", chat.scale());
        }
        root.addProperty("updatedAt", System.currentTimeMillis());
        root.add("participants", GSON.toJsonTree(participants));
        var items = new JsonArray();
        chat.history().forEach(items::add);
        root.add("history", items);

        Path destination = file(id, ".json");
        Path temporary = Files.createTempFile(directory, "conversation-", ".tmp");

        try {
            Files.writeString(temporary, root.toString());

            try {
                Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temporary, destination, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    public void clear(String id) throws IOException {
        Files.deleteIfExists(file(id, ".jsonl"));
        Files.deleteIfExists(file(id, ".json"));
    }

    public void clearAll() throws IOException {
        if (!Files.exists(directory)) return;
        try (var stream = Files.list(directory)) {
            stream.filter(Files::isRegularFile)
                    .filter(f -> f.getFileName().toString().matches("[a-f0-9-]{36}\\.jsonl?"))
                    .forEach(f -> {
                        try {
                            Files.deleteIfExists(f);
                        } catch (IOException e) {
                            throw new UncheckedIOException(e);
                        }
                    });
        }
    }

    record Saved(Map<String, String> participants, ChatContext chat) {
    }
}
