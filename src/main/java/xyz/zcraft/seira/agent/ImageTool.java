package xyz.zcraft.seira.agent;

import com.google.gson.*;
import xyz.zcraft.seira.bot.data.msg.PendingMessage;
import xyz.zcraft.seira.config.AgentConfig;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.regex.Pattern;

final class ImageTool {
    private static final Gson GSON = new Gson();
    private static final Pattern MARKDOWN_IMAGE = Pattern.compile("!\\[[^\\]]*]\\(([^\\s)]+)\\)");
    private static final Pattern DATA_IMAGE_BASE64 = Pattern.compile("data:image/[^;\\s)\"']+;base64,[A-Za-z0-9+/=_-]+");
    private static final String OMITTED_BASE64 = "[base64 image omitted]";

    static JsonElement execute(AgentConfig config, ChatCompletionsClient.ModelSelection selection, boolean edit,
                               JsonObject args, ToolRegistry.ToolContext context,
                               Function<byte[], String> uploadImage) throws IOException, InterruptedException {
        String model = edit ? selection.models().edit() : selection.models().image();
        if (model == null || model.isBlank()) {
            return GSON.toJsonTree(Map.of("error", edit ? "Image edit model is not configured" : "Image model is not configured"));
        }
        String route = edit ? selection.routes().edit() : selection.routes().image();
        String prompt = args.get("prompt").getAsString();
        if (prompt.isBlank()) throw new IllegalArgumentException("Prompt is required");
        if (args.has("image_url") && args.has("image_urls")) {
            throw new IllegalArgumentException("Use either image_url or image_urls");
        }
        List<String> images = args.has("image_url") ? List.of(args.get("image_url").getAsString())
                : array(args, "image_urls").asList().stream().map(JsonElement::getAsString).toList();
        if (edit && images.isEmpty()) throw new IllegalArgumentException("Image editing requires at least one image");
        for (String image : images) {
            if (!httpUrl(image)) throw new IllegalArgumentException("Image URL must use HTTP(S)");
        }

        String base = config.endpoint().replaceFirst("/+$", "");
        JsonObject body = requestBody(model, route, prompt, images);
        Duration timeout = Duration.ofSeconds(config.timeoutSeconds());
        HttpRequest request = HttpRequest.newBuilder(URI.create(base + route)).timeout(timeout)
                .header("Authorization", "Bearer " + config.apiKey())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString())).build();
        var builder = HttpClient.newBuilder().connectTimeout(timeout);
        if (config.proxy() != null && config.proxy().enabled()) {
            builder.proxy(ProxySelector.of(new InetSocketAddress(config.proxy().host(), config.proxy().port())));
        }
        try (var client = builder.build()) {
            var response = client.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() / 100 != 2) {
                throw new IOException("Image request " + route + " HTTP status " + response.statusCode() + " with body " + response.body());
            }
            var responseJson = JsonParser.parseString(response.body()).getAsJsonObject();
            var message = prepareMessage(responseJson, uploadImage);
            context.notice().accept(message);
            return result(responseJson, message);
        }
    }

    static PendingMessage prepareMessage(JsonObject response, Function<byte[], String> uploadImage) throws IOException {
        var message = parse(response);
        String data = message.getFileBase64();
        if (data == null) return message;

        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(data.replace("\r", "").replace("\n", ""));
        } catch (IllegalArgumentException e) {
            throw new IOException("Invalid Base64 image returned by image model", e);
        }
        String url = uploadImage.apply(bytes);
        if (url == null || !httpUrl(url)) throw new IOException("Image upload returned an invalid URL");
        message.setFileBase64(null);
        message.setFileUrl(url);
        return message.doUpload(false);
    }

    static JsonObject result(JsonObject response, PendingMessage message) {
        var result = new JsonObject();
        result.addProperty("sent", true);
        String url = message.getFileUrl();
        if (url == null) url = firstImageUrl(response);
        if (url != null) result.addProperty("image_url", url);
        result.add("response", sanitize(response));
        return result;
    }

    private static String firstImageUrl(JsonObject response) {
        for (var entry : array(response, "data")) {
            if (!entry.isJsonObject()) continue;
            String url = string(entry.getAsJsonObject(), "url");
            if (httpUrl(url)) return url;
        }
        return null;
    }

    static JsonElement sanitize(JsonElement element) {
        if (element == null || element.isJsonNull()) return JsonNull.INSTANCE;
        if (element.isJsonPrimitive()) {
            var primitive = element.getAsJsonPrimitive();
            if (!primitive.isString()) return primitive.deepCopy();
            return new JsonPrimitive(DATA_IMAGE_BASE64.matcher(primitive.getAsString()).replaceAll(OMITTED_BASE64));
        }
        if (element.isJsonArray()) {
            var copy = new JsonArray();
            for (var item : element.getAsJsonArray()) copy.add(sanitize(item));
            return copy;
        }
        var object = element.getAsJsonObject();
        boolean imageCall = "image_generation_call".equals(string(object, "type"));
        var copy = new JsonObject();
        for (var entry : object.entrySet()) {
            String key = entry.getKey();
            JsonElement value = entry.getValue();
            if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()) {
                String text = value.getAsString();
                if ("b64_json".equals(key) && !text.isBlank()) {
                    copy.addProperty(key, OMITTED_BASE64);
                    continue;
                }
                if (imageCall && "result".equals(key) && !text.isBlank() && !httpUrl(text)) {
                    copy.addProperty(key, OMITTED_BASE64);
                    continue;
                }
            }
            copy.add(key, sanitize(value));
        }
        return copy;
    }

    static JsonObject requestBody(String model, String route, String prompt, List<String> images) {
        var body = new JsonObject();
        body.addProperty("model", model);
        if (route.equals("/responses")) {
            var content = new JsonArray();
            content.add(GSON.toJsonTree(Map.of("type", "input_text", "text", prompt)));
            for (String image : images) {
                content.add(GSON.toJsonTree(Map.of("type", "input_image", "image_url", image)));
            }
            body.add("input", GSON.toJsonTree(List.of(Map.of("role", "user", "content", content))));
            body.addProperty("stream", false);
        } else {
            body.addProperty("prompt", prompt);
            body.addProperty("n", 1);
            if (!images.isEmpty()) {
                body.add("images", GSON.toJsonTree(images.stream().map(url -> Map.of("image_url", url)).toList()));
            }
        }
        return body;
    }

    static PendingMessage parse(JsonObject response) throws IOException {
        for (var entry : array(response, "data")) {
            if (!entry.isJsonObject()) continue;
            var image = entry.getAsJsonObject();
            var message = imageMessage(string(image, "b64_json"), true);
            if (message == null) message = imageMessage(string(image, "url"), false);
            if (message != null) return message;
        }
        for (var entry : array(response, "output")) {
            if (!entry.isJsonObject()) continue;
            var item = entry.getAsJsonObject();
            if ("image_generation_call".equals(string(item, "type"))) {
                var message = imageMessage(string(item, "result"), true);
                if (message != null) return message;
            }
            for (var value : array(item, "content")) {
                if (!value.isJsonObject()) continue;
                var part = value.getAsJsonObject();
                var message = imageMessage(string(part, "image_url"), false);
                if (message != null) return message;
                String text = string(part, "text").strip();
                var matcher = MARKDOWN_IMAGE.matcher(text);
                message = imageMessage(matcher.find() ? matcher.group(1) : text, false);
                if (message != null) return message;
            }
        }
        throw new IOException("Image response contained no image data or URL");
    }

    private static String string(JsonObject object, String key) {
        JsonElement value = object.get(key);
        return value != null && value.isJsonPrimitive() ? value.getAsString() : "";
    }

    private static JsonArray array(JsonObject object, String key) {
        JsonElement value = object.get(key);
        return value != null && value.isJsonArray() ? value.getAsJsonArray() : new JsonArray();
    }

    private static boolean httpUrl(String value) {
        try {
            URI uri = URI.create(value);
            return uri.getHost() != null && ("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()));
        } catch (IllegalArgumentException ignored) {
            return false;
        }
    }

    private static PendingMessage imageMessage(String value, boolean rawBase64) {
        if (value.isBlank()) return null;
        if (value.startsWith("data:image/")) {
            int start = value.indexOf(";base64,");
            if (start < 0 || start + 8 == value.length()) return null;
            return PendingMessage.ofImageBase64(value.substring(start + 8));
        }
        if (rawBase64) return PendingMessage.ofImageBase64(value);
        if (!httpUrl(value)) return null;
        var message = PendingMessage.ofFileUrl(value);
        message.setFileType(PendingMessage.FileType.IMAGE);
        return message;
    }
}
