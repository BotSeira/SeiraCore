package xyz.zcraft.seira.api;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import xyz.zcraft.seira.api.data.RawResponse;

import java.nio.charset.StandardCharsets;

public class ApiUtil {
    private static final Gson GSON = new Gson();

    public static RuntimeException parseHttpError(String responseBody, int statusCode, String fallbackMessage) {
        Integer errorCode = null;
        String message = fallbackMessage;
        try {
            JsonObject root = GSON.fromJson(responseBody, JsonObject.class);
            if (root != null) {
                if (root.has("data") && root.get("data").isJsonObject()) {
                    JsonObject data = root.getAsJsonObject("data");
                    errorCode = readCodeFromJsonObject(data);
                }
                if (root.has("message") && root.get("message").isJsonPrimitive()) {
                    message += "(" + root.get("message").getAsString() + ")";
                }
                if (errorCode == null) {
                    errorCode = readCodeFromJsonObject(root);
                }
            }
        } catch (Exception ignored) {
        }

//        if (statusCode == 500) {
//            message += "(" + (errorCode == null ? "未知错误码" : errorCode) + " / HTTP " + statusCode + " / 发生了一个内部错误)";
//        }

        return new ApiRequestException(errorCode, message, responseBody);
    }

    static Integer readCodeFromJsonObject(JsonObject object) {
        if (object == null || !object.has("code") || !object.get("code").isJsonPrimitive()) {
            return null;
        }
        try {
            return object.get("code").getAsInt();
        } catch (Exception ignored) {
            return null;
        }
    }

    static void ensureApiSuccess(RawResponse payload, String fallbackMessage) {
        if (payload == null) {
            throw new RuntimeException(fallbackMessage);
        }
        if (!payload.isSuccess()) {
            Integer errorCode = extractErrorCode(payload);
            String message = payload.getMessage() != null ? payload.getMessage() : fallbackMessage;
            throw new ApiRequestException(errorCode, message, payload.getData() != null ? payload.getData().toString() : null);
        }
    }

    static RuntimeException parseHttpError(byte[] responseBody, int statusCode, String fallbackMessage) {
        String bodyAsText = responseBody == null ? null : new String(responseBody, StandardCharsets.UTF_8);
        return parseHttpError(bodyAsText, statusCode, fallbackMessage);
    }

    static Integer extractErrorCode(RawResponse payload) {
        if (payload.getData() != null && payload.getData().isJsonObject()) {
            JsonObject data = payload.getData().getAsJsonObject();
            return readCodeFromJsonObject(data);
        }
        return null;
    }

    static boolean codeNotOk(int statusCode) {
        return statusCode < 200 || statusCode >= 300;
    }

    static JsonObject requireDataObject(RawResponse payload, String message) {
        if (payload.getData() == null || !payload.getData().isJsonObject()) {
            throw new RuntimeException(message);
        }
        return payload.getData().getAsJsonObject();
    }

    static JsonArray requireResultArray(RawResponse payload, String message) {
        JsonElement data = payload.getData();
        if (data != null && data.isJsonArray()) {
            return data.getAsJsonArray();
        }
        if (data == null || !data.isJsonObject()) {
            throw new RuntimeException(message);
        }

        JsonElement result = data.getAsJsonObject().get("result");
        if (result == null || !result.isJsonArray()) {
            throw new RuntimeException(message);
        }
        return result.getAsJsonArray();
    }
}
