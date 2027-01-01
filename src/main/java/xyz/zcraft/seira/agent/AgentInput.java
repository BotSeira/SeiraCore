package xyz.zcraft.seira.agent;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import xyz.zcraft.seira.bot.data.Attachment;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;

interface AgentInput {
    int MAX_HISTORY_TEXT_LENGTH = 8192;
    String OMITTED_HISTORY_IMAGE = "[历史图片已省略]";

    static JsonObject message(String role, String content) {
        var item = new JsonObject();
        item.addProperty("role", role);
        item.addProperty("content", content);
        return item;
    }

    static void append(List<JsonObject> items, List<AgentInput> input) {
        var images = new JsonArray();
        for (AgentInput item : input) {
            if (!(item instanceof ToolResult) && !images.isEmpty()) {
                items.add(Codec.imageMessage(images));
                images = new JsonArray();
            }
            switch (item) {
                case Text(var role, var content) -> items.add(message(role, content));
                case UserMessage user -> items.add(Codec.userMessage(user));
                case ToolResult result -> {
                    var tool = message("tool", result.output().toString());
                    tool.addProperty("tool_call_id", result.callId());
                    items.add(tool);
                    if (!result.images().isEmpty()) {
                        images.add(Codec.inputText("工具调用 " + result.callId() + " 返回的图片："));
                        for (String url : result.images()) {
                            String dataUrl = ImageCache.fetchDataUrl(url, null);
                            images.add(dataUrl == null ? Codec.inputText(Codec.MISSING_IMAGE) : Codec.inputImage(dataUrl));
                        }
                    }
                }
                default -> throw new AssertionError();
            }
        }
        if (!images.isEmpty()) items.add(Codec.imageMessage(images));
    }

    static JsonObject withoutImages(JsonObject item) {
        if (!item.get("content").isJsonArray()) return item;
        var text = new StringBuilder();
        for (var part : item.getAsJsonArray("content")) {
            var value = part.getAsJsonObject();
            text.append(value.has("text") ? value.get("text").getAsString() : OMITTED_HISTORY_IMAGE).append('\n');
        }
        return message("user", text.toString());
    }

    record Text(String role, String content) implements AgentInput {
    }

    record UserMessage(String id, String name, String nick, String time, String quote, String text,
                       List<User> users, List<Attachment> attachments) implements AgentInput {
        List<Attachment> images() {
            return attachments.stream()
                    .filter(attachment -> attachment != null && attachment.contentType() != null && attachment.contentType()
                            .split(";", 2)[0].trim().toLowerCase(Locale.ROOT).startsWith("image/"))
                    .toList();
        }
    }

    record User(String id, String nickname, Long osuUid, String osuUsername) {
    }

    record ToolResult(String callId, JsonElement output, List<String> images) implements AgentInput {
        ToolResult(String callId, JsonElement output) {
            this(callId, output, List.of());
        }
    }

    final class Codec {
        private static final Gson GSON = new Gson();
        private static final String MISSING_IMAGE = "[图片附件已不可用，请向用户说明，不能猜测图片内容]";

        private Codec() {
        }

        private static JsonObject userMessage(UserMessage message) {
            String metadata = metadataText(message);
            var item = message("user", metadata);
            var images = message.images();
            if (images.isEmpty()) return item;

            var content = new JsonArray();
            content.add(inputText(metadata));
            var seen = new LinkedHashSet<String>();
            for (Attachment attachment : images) {
                if (attachment.url() == null || attachment.url().isBlank()) {
                    content.add(inputText(MISSING_IMAGE));
                    continue;
                }
                if (!seen.add(attachment.url().trim())) continue;
                String dataUrl = ImageCache.fetchDataUrl(attachment.url(), attachment.contentType());
                if (dataUrl == null) {
                    content.add(inputText(MISSING_IMAGE));
                } else {
                    content.add(inputImage(dataUrl));
                }
            }
            item.add("content", content);
            return item;
        }

        private static JsonObject imageMessage(JsonArray content) {
            var item = new JsonObject();
            item.addProperty("role", "user");
            item.add("content", content);
            return item;
        }

        private static JsonObject inputImage(String url) {
            var image = new JsonObject();
            image.addProperty("type", "image_url");
            var source = new JsonObject();
            source.addProperty("url", url);
            image.add("image_url", source);
            return image;
        }

        private static String metadataText(UserMessage message) {
            var metadata = new JsonObject();
            metadata.addProperty("id", message.id());
            metadata.addProperty("name", message.name());
            metadata.addProperty("nick", message.nick());
            metadata.addProperty("time", message.time());
            metadata.addProperty("quote", message.quote());
            metadata.addProperty("text", message.text());
            var users = new JsonArray();
            for (User user : message.users()) {
                var item = new JsonObject();
                item.addProperty("id", user.id());
                item.addProperty("nickname", user.nickname());
                item.addProperty("osu_uid", user.osuUid());
                item.addProperty("osu_username", user.osuUsername());
                users.add(item);
            }
            metadata.add("users", users);
            metadata.add("attachments", GSON.toJsonTree(message.attachments()));
            return metadata.toString();
        }

        private static JsonObject inputText(String text) {
            var part = new JsonObject();
            part.addProperty("type", "text");
            part.addProperty("text", text);
            return part;
        }
    }
}
