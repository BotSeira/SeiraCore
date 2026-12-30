package xyz.zcraft.seira.api;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import xyz.zcraft.seira.Seira;
import xyz.zcraft.seira.api.data.MinecraftServerStatus;
import xyz.zcraft.seira.api.data.RawResponse;
import xyz.zcraft.seira.api.data.gacha.GachaCardOwn;
import xyz.zcraft.seira.api.data.gacha.GachaPlayer;
import xyz.zcraft.seira.api.data.gacha.Guide;
import xyz.zcraft.seira.api.data.ncm.MatchResult;
import xyz.zcraft.seira.api.data.ncm.Playlist;
import xyz.zcraft.seira.api.data.ncm.Song;
import xyz.zcraft.seira.util.Query;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

public class AsteroidApi {
    private static final String ENDPOINT;
    private static final String TOKEN;
    private static final HttpClient CLIENT = HttpClient.newBuilder().connectTimeout(Duration.ofMinutes(5)).build();
    private static final Gson GSON = new Gson();
    private static final Logger LOG = LogManager.getLogger(AsteroidApi.class);

    static {
        ENDPOINT = Seira.getConfig().asteroid().endpoint();
        TOKEN = Seira.getConfig().asteroid().token();
    }

    private static HttpRequest.Builder requestBuilder(String path) {
        HttpRequest.Builder builder = HttpRequest.newBuilder();
        if (TOKEN != null && !TOKEN.isBlank()) {
            builder.header("Authorization", "Bearer " + TOKEN);
        }
        builder.uri(URI.create(ENDPOINT + path));
        return builder;
    }

    public static MinecraftServerStatus getMinecraftServerStatus(String addr) {
        try {
            var request = requestBuilder("/minecraft/servers/" + URLEncoder.encode(addr, StandardCharsets.UTF_8).replace("+", "%20") + "/status")
                    .GET()
                    .build();

            final HttpResponse<String> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());

            if (response.statusCode() != 200) {
                throw ApiUtil.parseHttpError(response.body(), response.statusCode(), "获取 MC 服务器状态失败");
            }

            final RawResponse r = GSON.fromJson(response.body(), RawResponse.class);
            ApiUtil.ensureApiSuccess(r, "获取 MC 服务器状态失败");

            return GSON.fromJson(r.getData(), MinecraftServerStatus.class);
        } catch (Exception e) {
            throw new RuntimeException("获取 MC 服务器状态失败", e);
        }
    }

    public static ServerStatus getServerStatus() {
        try {
            var request = requestBuilder("/health")
                    .GET()
                    .build();

            final HttpResponse<String> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
            final RawResponse rawResponse = GSON.fromJson(response.body(), RawResponse.class);

            if (response.statusCode() == 200
                    && response.body() != null
                    && rawResponse != null
                    && rawResponse.isSuccess()) {
                final JsonElement rawResponseData = rawResponse.getData();
                if (rawResponseData != null && rawResponseData.isJsonObject()) {
                    JsonObject data = rawResponseData.getAsJsonObject();
                    return new ServerStatus(true, data.get("version").getAsString());
                }
                return new ServerStatus(true, "?");
            }
        } catch (Exception e) {
            LOG.error("Failed to get server status", e);
        }

        LOG.warn("Asteroid server is down.");
        return new ServerStatus(false, null);
    }

    public static List<Song> searchSong(String keywords) {
        try {
            var request = requestBuilder("/ncm/songs/search?q=" + URLEncoder.encode(keywords, StandardCharsets.UTF_8))
                    .GET()
                    .build();

            final HttpResponse<String> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
            if (ApiUtil.codeNotOk(response.statusCode())) {
                throw ApiUtil.parseHttpError(response.body(), response.statusCode(), "搜索歌曲失败");
            }
            final RawResponse rawResponse = GSON.fromJson(response.body(), RawResponse.class);

            ApiUtil.ensureApiSuccess(rawResponse, "搜索歌曲失败");

            final JsonElement rawResponseData = rawResponse.getData();
            if (rawResponseData != null && rawResponseData.isJsonObject()) {
                JsonObject data = rawResponseData.getAsJsonObject();
                final JsonArray resultArr = data.getAsJsonArray("result");
                if (resultArr == null) return List.of();

                List<Song> songs = new ArrayList<>(resultArr.size());

                for (JsonElement jsonElement : resultArr) {
                    songs.add(GSON.fromJson(jsonElement, Song.class));
                }

                return songs;
            } else {
                return List.of();
            }
        } catch (Exception e) {
            LOG.error("Failed to search songs", e);
            throw new RuntimeException("搜索歌曲失败", e);
        }
    }

    public static String getSongUrl(long id) {
        try {
            var request = requestBuilder("/ncm/songs/" + id + "/url")
                    .GET()
                    .build();

            final HttpResponse<String> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
            if (ApiUtil.codeNotOk(response.statusCode())) {
                throw ApiUtil.parseHttpError(response.body(), response.statusCode(), "获取歌曲URL失败");
            }
            final RawResponse rawResponse = GSON.fromJson(response.body(), RawResponse.class);

            ApiUtil.ensureApiSuccess(rawResponse, "获取歌曲URL失败");

            final JsonElement rawResponseData = rawResponse.getData();
            if (rawResponseData != null && rawResponseData.isJsonObject()) {
                JsonObject data = rawResponseData.getAsJsonObject();
                return data.get("url").getAsString();
            } else {
                return null;
            }
        } catch (Exception e) {
            LOG.error("Failed to get song url", e);
            throw new RuntimeException("获取歌曲URL失败", e);
        }
    }

    public static List<MatchResult> matchSong(long beatmapsetId) {
        JsonObject payload = new JsonObject();
        payload.addProperty("url", "https://b.ppy.sh/preview/" + beatmapsetId + ".mp3");
        payload.addProperty("startSeconds", 1);
        payload.addProperty("duration", 3);
        try {
            var request = requestBuilder("/ncm/songs/match")
                    .POST(HttpRequest.BodyPublishers.ofString(payload.toString()))
                    .build();

            final HttpResponse<String> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
            if (ApiUtil.codeNotOk(response.statusCode())) {
                throw ApiUtil.parseHttpError(response.body(), response.statusCode(), "识曲失败");
            }
            final RawResponse rawResponse = GSON.fromJson(response.body(), RawResponse.class);

            ApiUtil.ensureApiSuccess(rawResponse, "识曲失败");

            final JsonElement rawResponseData = rawResponse.getData();
            if (rawResponseData != null && rawResponseData.isJsonObject()) {
                JsonObject data = rawResponseData.getAsJsonObject();
                final JsonArray resultArr = data.getAsJsonArray("result");
                if (resultArr == null) return List.of();

                List<MatchResult> songs = new ArrayList<>(resultArr.size());

                for (JsonElement jsonElement : resultArr) {
                    songs.add(GSON.fromJson(jsonElement, MatchResult.class));
                }

                return songs;
            } else {
                return List.of();
            }
        } catch (Exception e) {
            LOG.error("Failed to match song", e);
            return List.of();
        }
    }

    public static List<Song> getPlaylistSongs(long playlistId, Integer limit, Integer offset) {
        try {
            var request = requestBuilder("/ncm/playlists/" + playlistId + "/songs" + Query.create().param("limit", limit).param("offset", offset).build())
                    .GET()
                    .build();

            final HttpResponse<String> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
            if (ApiUtil.codeNotOk(response.statusCode())) {
                throw ApiUtil.parseHttpError(response.body(), response.statusCode(), "获取歌单失败");
            }
            final RawResponse rawResponse = GSON.fromJson(response.body(), RawResponse.class);

            ApiUtil.ensureApiSuccess(rawResponse, "获取歌单失败");

            final JsonElement rawResponseData = rawResponse.getData();
            if (rawResponseData != null && rawResponseData.isJsonObject()) {
                JsonObject data = rawResponseData.getAsJsonObject();
                final JsonArray resultArr = data.getAsJsonArray("result");
                if (resultArr == null) return List.of();

                List<Song> songs = new ArrayList<>(resultArr.size());

                for (JsonElement jsonElement : resultArr) {
                    songs.add(GSON.fromJson(jsonElement, Song.class));
                }

                return songs;
            } else {
                return List.of();
            }
        } catch (Exception e) {
            LOG.error("Failed to get playlist songs", e);
            throw new RuntimeException("获取歌单失败", e);
        }
    }

    public static Playlist getPlaylistDetail(long playlistId) {
        try {
            var request = requestBuilder("/ncm/playlists/" + playlistId)
                    .GET()
                    .build();

            final HttpResponse<String> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
            if (ApiUtil.codeNotOk(response.statusCode())) {
                throw ApiUtil.parseHttpError(response.body(), response.statusCode(), "获取歌单失败");
            }
            final RawResponse rawResponse = GSON.fromJson(response.body(), RawResponse.class);

            ApiUtil.ensureApiSuccess(rawResponse, "获取歌单失败");

            final JsonElement rawResponseData = rawResponse.getData();
            if (rawResponseData != null && rawResponseData.isJsonObject()) {
                return GSON.fromJson(rawResponseData.getAsJsonObject(), Playlist.class);
            } else {
                return null;
            }
        } catch (Exception e) {
            LOG.error("Failed to get playlist songs", e);
            throw new RuntimeException("获取歌单失败", e);
        }
    }

    public static List<GachaCardOwn> getGachaCardOwners(long uid) {
        try {
            var request = requestBuilder("/gacha/players/" + uid + "/owners")
                    .GET()
                    .build();

            final HttpResponse<String> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
            if (ApiUtil.codeNotOk(response.statusCode())) {
                throw ApiUtil.parseHttpError(response.body(), response.statusCode(), "获取卡片所有者失败");
            }
            final RawResponse rawResponse = GSON.fromJson(response.body(), RawResponse.class);

            ApiUtil.ensureApiSuccess(rawResponse, "获取卡片所有者失败");

            final JsonElement rawResponseData = rawResponse.getData();
            if (rawResponseData != null && rawResponseData.isJsonObject()) {
                JsonObject data = rawResponseData.getAsJsonObject();
                final JsonArray resultArr = data.getAsJsonArray("result");
                if (resultArr == null) return List.of();

                List<GachaCardOwn> owns = new ArrayList<>(resultArr.size());

                for (JsonElement jsonElement : resultArr) {
                    owns.add(GSON.fromJson(jsonElement, GachaCardOwn.class));
                }

                return owns;
            } else {
                return List.of();
            }
        } catch (Exception e) {
            LOG.error("Failed to get card owners", e);
            throw new RuntimeException("获取卡片所有者失败", e);
        }
    }

    public static List<GachaPlayer> searchGachaPlayer(String query) {
        try {
            var request = requestBuilder("/gacha/players/search?q=" + URLEncoder.encode(query, StandardCharsets.UTF_8) + "&sort=popular&limit=100&offset=0")
                    .GET()
                    .build();

            final HttpResponse<String> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
            if (ApiUtil.codeNotOk(response.statusCode())) {
                throw ApiUtil.parseHttpError(response.body(), response.statusCode(), "获取卡片信息失败");
            }
            final RawResponse rawResponse = GSON.fromJson(response.body(), RawResponse.class);

            ApiUtil.ensureApiSuccess(rawResponse, "获取卡片信息失败");

            final JsonElement rawResponseData = rawResponse.getData();
            if (rawResponseData != null && rawResponseData.isJsonObject()) {
                JsonObject data = rawResponseData.getAsJsonObject();
                final JsonArray resultArr = data.getAsJsonArray("result");
                if (resultArr == null) return List.of();

                List<GachaPlayer> players = new ArrayList<>(resultArr.size());

                for (JsonElement jsonElement : resultArr) {
                    players.add(GSON.fromJson(jsonElement, GachaPlayer.class));
                }

                return players;
            } else {
                return List.of();
            }
        } catch (Exception e) {
            LOG.error("Failed to search player card", e);
            throw new RuntimeException("获取卡片信息失败", e);
        }
    }

    @Deprecated
    public static byte[] getGachaProfile(String username) {
        try {
            var request = requestBuilder("/gacha/users/" + URLEncoder.encode(username, StandardCharsets.UTF_8).replace("+", "%20") + "/profile")
                    .GET()
                    .build();

            final HttpResponse<byte[]> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofByteArray());
            if (ApiUtil.codeNotOk(response.statusCode())) {
                throw ApiUtil.parseHttpError(response.body(), response.statusCode(), "获取用户信息失败");
            }

            return response.body();
        } catch (Exception e) {
            LOG.error("Failed to gacha user profile", e);
            throw new RuntimeException("获取用户信息失败", e);
        }
    }

    public static byte[] getGachaItemMarketTrend(String itemId, String scale) {
        try {
            var request = requestBuilder("/gacha/market/items/" + URLEncoder.encode(itemId, StandardCharsets.UTF_8).replace("+", "%20")
                    + "/trend?scale=" + URLEncoder.encode(scale, StandardCharsets.UTF_8))
                    .GET()
                    .build();

            final HttpResponse<byte[]> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofByteArray());
            if (ApiUtil.codeNotOk(response.statusCode())) {
                throw ApiUtil.parseHttpError(response.body(), response.statusCode(), "获取市场趋势失败");
            }

            return response.body();
        } catch (Exception e) {
            LOG.error("Failed to gacha market trend", e);
            throw new RuntimeException("获取市场趋势失败", e);
        }
    }

    public static byte[] getGachaPlayerMarketTrend(String player, boolean sig, String scale) {
        try {
            var request = requestBuilder("/gacha/market/players/" + URLEncoder.encode(player, StandardCharsets.UTF_8).replace("+", "%20")
                    + "/trend?scale=" + URLEncoder.encode(scale, StandardCharsets.UTF_8) + "&sig=" + sig)
                    .GET()
                    .build();

            final HttpResponse<byte[]> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofByteArray());
            if (ApiUtil.codeNotOk(response.statusCode())) {
                throw ApiUtil.parseHttpError(response.body(), response.statusCode(), "获取市场趋势失败");
            }

            return response.body();
        } catch (Exception e) {
            LOG.error("Failed to gacha market trend", e);
            throw new RuntimeException("获取市场趋势失败", e);
        }
    }

    public static Guide getGachaPlayerMarketGuide(String username) {
        try {
            var request = requestBuilder("/gacha/market/players/" + URLEncoder.encode(username, StandardCharsets.UTF_8).replace("+", "%20") + "/guide")
                    .GET()
                    .build();

            final HttpResponse<String> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
            if (ApiUtil.codeNotOk(response.statusCode())) {
                throw ApiUtil.parseHttpError(response.body(), response.statusCode(), "获取玩家市场摘要失败");
            }
            final RawResponse rawResponse = GSON.fromJson(response.body(), RawResponse.class);

            ApiUtil.ensureApiSuccess(rawResponse, "获取玩家市场摘要失败");

            final JsonElement rawResponseData = rawResponse.getData();
            if (rawResponseData != null && rawResponseData.isJsonObject()) {
                return GSON.fromJson(rawResponseData, Guide.class);
            } else {
                return null;
            }
        } catch (Exception e) {
            LOG.error("Failed to get gacha player market guide", e);
            throw new RuntimeException("获取玩家市场摘要失败", e);
        }
    }

    public static byte[] getBurningText(String text) {
        try {
            var request = requestBuilder("/burning-text?text=" + URLEncoder.encode(text, StandardCharsets.UTF_8))
                    .GET()
                    .build();

            final HttpResponse<byte[]> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofByteArray());
            if (ApiUtil.codeNotOk(response.statusCode())) {
                throw ApiUtil.parseHttpError(response.body(), response.statusCode(), "获取燃烧文字GIF失败");
            }

            return response.body();
        } catch (Exception e) {
            LOG.error("Failed to burning text gif", e);
            throw new RuntimeException("获取燃烧文字GIF失败", e);
        }
    }

    public record ServerStatus(boolean online, String version) {
    }
}
