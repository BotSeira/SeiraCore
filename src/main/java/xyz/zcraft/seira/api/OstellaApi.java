package xyz.zcraft.seira.api;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import xyz.zcraft.osu.model.*;
import xyz.zcraft.osu.model.multiplayer.Room;
import xyz.zcraft.seira.Seira;
import xyz.zcraft.seira.api.data.*;
import xyz.zcraft.seira.bot.data.FileInfo;
import xyz.zcraft.seira.command.ResolutionException;
import xyz.zcraft.seira.command.parse.SnapshotSelection;
import xyz.zcraft.seira.data.UserStatRecord;
import xyz.zcraft.seira.util.TimeDurationParser;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;

public class OstellaApi {
    private static final String OSU_AUTHORIZATION_HEADER = "X-Osu-Authorization";
    private static final String ENDPOINT;
    private static final String TOKEN;
    private static final HttpClient CLIENT = HttpClient.newBuilder().connectTimeout(Duration.ofMinutes(5)).build();
    private static final Gson GSON = new Gson();
    private static final int REPLAY_POLL_INTERVAL_MS = 5000;
    private static final int REPLAY_MAX_POLL_ATTEMPTS = 1000;

    static {
        ENDPOINT = Seira.getConfig().ostella().endpoint();
        TOKEN = Seira.getConfig().ostella().token();
    }

    private static HttpRequest.Builder requestBuilder() {
        HttpRequest.Builder builder = HttpRequest.newBuilder();
        if (TOKEN != null && !TOKEN.isBlank()) {
            builder.header("Authorization", "Bearer " + TOKEN);
        }
        return builder;
    }

    private static HttpRequest.Builder withOsuAuthorization(HttpRequest.Builder builder, String accessToken) {
        return builder.header(OSU_AUTHORIZATION_HEADER, "Bearer " + accessToken);
    }

    public static Response<List<FriendEntry>> getFollowed(String accessToken) {
        try {
            HttpRequest request = withOsuAuthorization(requestBuilder(), accessToken)
                    .uri(URI.create(ENDPOINT + "/users/me/friends"))
                    .GET()
                    .build();

            final HttpResponse<String> send = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());

            if (send.statusCode() != 200) {
                throw ApiUtil.parseHttpError(send.body(), send.statusCode(), "获取好友列表失败");
            }

            final RawResponse r = GSON.fromJson(send.body(), RawResponse.class);
            ApiUtil.ensureApiSuccess(r, "获取好友列表失败");
            final JsonArray data = ApiUtil.requireResultArray(r, "获取好友响应缺少结果数组");

            LinkedList<FriendEntry> followed = new LinkedList<>();

            for (JsonElement datum : data) {
                followed.add(GSON.fromJson(datum, FriendEntry.class));
            }

            return Response.<List<FriendEntry>>fromHeaders(send.headers())
                    .content(followed)
                    .build();
        } catch (IOException | InterruptedException e) {
            throw requestFailure(e);
        }
    }

    public static Response<UserExtended> getSelf(String accessToken) {
        try {
            HttpRequest request = withOsuAuthorization(requestBuilder(), accessToken)
                    .uri(URI.create(ENDPOINT + "/users/me"))
                    .GET()
                    .build();

            final HttpResponse<String> send = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());

            if (send.statusCode() != 200) {
                throw ApiUtil.parseHttpError(send.body(), send.statusCode(), "获取用户信息失败");
            }

            final RawResponse r = GSON.fromJson(send.body(), RawResponse.class);
            ApiUtil.ensureApiSuccess(r, "获取用户信息失败");
            final var data = r.getData().getAsJsonObject();

            return Response.<UserExtended>fromHeaders(send.headers())
                    .content(GSON.fromJson(data, UserExtended.class))
                    .build();
        } catch (IOException | InterruptedException e) {
            throw requestFailure(e);
        }
    }

    public static Response<Base64Bytes> getBoNResponse(int end, int start, long uid, List<String> filters) {
        return getBase64BytesResponse(
                "/users/" + uid + "/scores/bestof?" + encodeScoreRange(start, end) + encodeScoreFilters(filters),
                "获取最好成绩失败",
                null
        );
    }

    public static Response<Base64Bytes> getBestDerankedResponse(int end, int start, long uid) {
        return getBase64BytesResponse(
                "/users/" + uid + "/scores/deranked-best?" + encodeScoreRange(start, end),
                "获取最好成绩失败",
                null
        );
    }

    public static List<PpCalculator> getPpCalculators() {
        String error = "获取 PP 计算器列表失败";
        try {
            var request = requestBuilder().uri(URI.create(ENDPOINT + "/pp/calculators")).GET().build();
            var response = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                throw ApiUtil.parseHttpError(response.body(), response.statusCode(), error);
            }
            var raw = GSON.fromJson(response.body(), RawResponse.class);
            ApiUtil.ensureApiSuccess(raw, error);
            var data = ApiUtil.requireResultArray(raw, error);
            return List.of(GSON.fromJson(data, PpCalculator[].class));
        } catch (IOException | InterruptedException e) {
            throw requestFailure(e);
        }
    }

    private static String calculatorQuery(String version, String baseVersion) {
        return "?version=" + URLEncoder.encode(version, StandardCharsets.UTF_8)
                + (baseVersion == null ? "" : "&baseVersion=" + URLEncoder.encode(baseVersion, StandardCharsets.UTF_8));
    }

    public static Response<Base64Bytes> getReworkedBestResponse(long uid, String version, String baseVersion) {
        return getBase64BytesResponse(
                "/users/" + uid + "/scores/bestof/recalculate" + calculatorQuery(version, baseVersion),
                "获取Rework最好成绩失败",
                null
        );
    }

    public static Response<Base64Bytes> getReworkedScoreResponse(String scoreId, String version, String baseVersion) {
        return getBase64BytesResponse(
                "/scores/" + scoreId + "/recalculate" + calculatorQuery(version, baseVersion),
                "获取Rework成绩失败",
                null
        );
    }

    public record PpCalculator(int id, String name, String description, String date, String commit) {
    }

    public static Response<Base64Bytes> getUserInfoResponse(long uid) {
        return getBase64BytesResponse(
                "/users/" + uid,
                "获取玩家资料失败",
                null
        );
    }

    public static Response<Base64Bytes> getUserEtxResponse(long uid) {
        return getBase64BytesResponse(
                "/users/" + uid + "/etx",
                "获取玩家 ETX 失败",
                null
        );
    }

    public static Response<Base64Bytes> getUserCardResponse(long uid) {
        return getBase64BytesResponse(
                "/users/" + uid + "/card",
                "获取玩家卡片失败",
                null
        );
    }

    public static UserExtended getUserRaw(long uid) {
        try {
            HttpRequest request = requestBuilder()
                    .uri(URI.create(ENDPOINT + "/users/" + uid))
                    .header("Accept", "application/json")
                    .GET()
                    .build();

            final HttpResponse<String> send = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());

            if (send.statusCode() != 200) {
                throw ApiUtil.parseHttpError(send.body(), send.statusCode(), "获取用户信息失败");
            }

            final RawResponse r = GSON.fromJson(send.body(), RawResponse.class);
            ApiUtil.ensureApiSuccess(r, "获取用户信息失败");
            final var data = r.getData().getAsJsonObject();

            return GSON.fromJson(data, UserExtended.class);
        } catch (IOException | InterruptedException e) {
            throw requestFailure(e);
        }
    }

    public static UserHistory getUserHistory(long uid, int days) {
        try {
            HttpRequest request = requestBuilder()
                    .uri(URI.create(ENDPOINT + "/users/" + uid + "/history?days=" + days))
                    .header("Accept", "application/json")
                    .GET()
                    .build();

            final HttpResponse<String> send = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());

            if (send.statusCode() != 200) {
                throw ApiUtil.parseHttpError(send.body(), send.statusCode(), "获取用户历史失败");
            }

            final RawResponse r = GSON.fromJson(send.body(), RawResponse.class);
            ApiUtil.ensureApiSuccess(r, "获取用户历史失败");
            final var data = r.getData().getAsJsonObject();

            return GSON.fromJson(data, UserHistory.class);
        } catch (IOException | InterruptedException e) {
            throw requestFailure(e);
        }
    }

    @SuppressWarnings("unused")
    public static Response<Base64Bytes> getTodayBestResponse(long uid) {
        return getTodayBestResponse(uid, 1);
    }

    public static Response<Base64Bytes> getTodayBestResponse(long uid, int days) {
        return getBase64BytesResponse(
                "/users/" + uid + "/scores/today-best?days=" + days,
                "获取近期BP失败",
                null
        );
    }

    public static Response<Base64Bytes> getGroupLeaderboardResponse(long beatmapId, List<Long> uids, boolean update) {
        return getBase64BytesResponse(
                "/beatmaps/" + beatmapId + "/leaderboards?update=" + update,
                "获取群排行失败",
                GSON.toJsonTree(Map.of("uids", uids)).toString()
        );
    }

    public static String getDaily() {
        try {
            HttpRequest request = requestBuilder()
                    .uri(URI.create(ENDPOINT + "/daily"))
                    .GET()
                    .build();

            final HttpResponse<String> send = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());

            if (send.statusCode() != 200) {
                throw ApiUtil.parseHttpError(send.body(), send.statusCode(), "获取每日挑战失败");
            }

            final RawResponse r = GSON.fromJson(send.body(), RawResponse.class);
            ApiUtil.ensureApiSuccess(r, "获取每日挑战失败");
            final JsonObject data = r.getData().getAsJsonObject();

            String mods = null;
            if (data.has("required_mods") && !data.get("required_mods").isJsonNull())
                mods = data.get("required_mods").getAsString();
            return String.format(
                    """
                            ## 今日挑战
                            > %s
                            > 曲名: %s
                            > 难度: %.2f* %s
                            > 参与人数: %d
                            > 模组: %s""",
                    data.get("name").getAsString(),
                    data.get("title").getAsString(),
                    data.get("difficulty_rating").getAsFloat(),
                    data.get("version").getAsString(),
                    data.get("participant_count").getAsInt(),
                    mods == null || mods.isBlank() ? "NM" : mods
            );
        } catch (IOException | InterruptedException e) {
            throw requestFailure(e);
        }
    }

    public static Response<Room> getMultiplayerRoom(String accessToken) {
        try {
            HttpRequest request = withOsuAuthorization(requestBuilder(), accessToken)
                    .uri(URI.create(ENDPOINT + "/multiplayer/rooms/current"))
                    .GET()
                    .build();

            final HttpResponse<String> send = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());

            if (send.statusCode() != 200) {
                throw ApiUtil.parseHttpError(send.body(), send.statusCode(), "获取好友列表失败");
            }

            final RawResponse r = GSON.fromJson(send.body(), RawResponse.class);
            ApiUtil.ensureApiSuccess(r, "获取好友列表失败");
            final JsonObject data = r.getData().getAsJsonObject();

            return Response.<Room>fromHeaders(send.headers())
                    .content(GSON.fromJson(data, Room.class))
                    .build();
        } catch (IOException | InterruptedException e) {
            throw requestFailure(e);
        }
    }

    @SuppressWarnings("unused")
    public static Response<Base64Bytes> getRecentResponse(int n, long uid, boolean includeFail) {
        return getRecentResponse(n, uid, includeFail, List.of());
    }

    public static Response<Base64Bytes> getRecentResponse(int n, long uid, boolean includeFail, List<String> filters) {
        return getRecentResponse(n, 1, uid, includeFail, filters);
    }

    public static Response<Base64Bytes> getRecentResponse(
            int end,
            int start,
            long uid,
            boolean includeFail,
            List<String> filters
    ) {
        return getBase64BytesResponse(
                "/users/" + uid + "/scores/recent?" + encodeScoreRange(start, end) + "&fail=" + includeFail
                        + encodeScoreFilters(filters),
                "获取最近成绩失败",
                null
        );
    }

    private static String encodeScoreRange(int start, int end) {
        return "start=" + start + "&end=" + end;
    }

    private static String encodeScoreFilters(List<String> filters) {
        if (filters == null || filters.isEmpty()) {
            return "";
        }
        return "&filters=" + URLEncoder.encode(String.join(",", filters), StandardCharsets.UTF_8);
    }

    public static Response<Base64Bytes> getBeatmapResponse(long beatmapId, String mod) {
        return getBase64BytesResponse("/beatmaps/" + beatmapId + (mod != null ? "?mod=" + URLEncoder.encode(mod, StandardCharsets.UTF_8) : ""), "获取谱面失败", null);
    }

    public static Response<Base64Bytes> getBeatmapUserScores(long beatmapId, long userId) {
        return getBase64BytesResponse("/users/%d/scores/beatmaps/%d/all".formatted(userId, beatmapId), "获取谱面成绩失败", null);
    }

    public static Response<Base64Bytes> getBeatmapAnalysisResponse(long beatmapId, String mod) {
        String query = "/beatmaps/" + beatmapId + "/analysis";
        if (mod != null && !mod.isBlank()) {
            query += "?mod=" + URLEncoder.encode(mod, StandardCharsets.UTF_8);
        }
        return getBase64BytesResponse(query, "获取谱面分析失败", null);
    }

    @SuppressWarnings("unused")
    public static Response<Base64Bytes> getBeatmapsetBgResponse(long beatmapsetId) {
        return getBase64BytesResponse("/beatmapsets/" + beatmapsetId + "/background", "获取谱面集失败", null);
    }

    public static Response<Base64Bytes> getBeatmapBgResponse(long beatmapId) {
        return getBase64BytesResponse("/beatmaps/" + beatmapId + "/background", "获取谱面失败", null);
    }

    public static Response<Base64Bytes> getBeatmapsetResponse(long beatmapsetId) {
        return getBase64BytesResponse("/beatmapsets/" + beatmapsetId, "获取谱面集失败", null);
    }

    public static Beatmapset getBeatmapsetRaw(long id) {
        try {
            var builder = requestBuilder()
                    .uri(URI.create(ENDPOINT + "/beatmapsets/" + id))
                    .header("Accept", "application/json");

            final HttpResponse<String> send = CLIENT.send(builder.build(), HttpResponse.BodyHandlers.ofString());

            if (send.statusCode() != 200) {
                throw ApiUtil.parseHttpError(send.body(), send.statusCode(), "获取谱面集失败");
            }

            final RawResponse r = GSON.fromJson(send.body(), RawResponse.class);
            ApiUtil.ensureApiSuccess(r, "获取谱面集失败");
            final JsonObject data = r.getData().getAsJsonObject();

            return GSON.fromJson(data, Beatmapset.class);
        } catch (IOException | InterruptedException e) {
            throw requestFailure(e);
        }
    }

    public static Score getScoreRaw(long id) {
        try {
            var builder = requestBuilder()
                    .uri(URI.create(ENDPOINT + "/scores/" + id))
                    .header("Accept", "application/json");

            final HttpResponse<String> send = CLIENT.send(builder.build(), HttpResponse.BodyHandlers.ofString());

            if (send.statusCode() != 200) {
                throw ApiUtil.parseHttpError(send.body(), send.statusCode(), "获取成绩失败");
            }

            final RawResponse r = GSON.fromJson(send.body(), RawResponse.class);
            ApiUtil.ensureApiSuccess(r, "获取成绩失败");
            final JsonObject data = r.getData().getAsJsonObject();

            return GSON.fromJson(data, Score.class);
        } catch (IOException | InterruptedException e) {
            throw requestFailure(e);
        }
    }

    public static void removeScore(long scoreId, Long userId) {
        try {
            var builder = requestBuilder()
                    .uri(URI.create(ENDPOINT + "/scores/" + scoreId + (userId != null ? "?user=" + userId : "")))
                    .header("Accept", "application/json")
                    .DELETE();

            final HttpResponse<String> send = CLIENT.send(builder.build(), HttpResponse.BodyHandlers.ofString());

            if (send.statusCode() != 200) {
                throw ApiUtil.parseHttpError(send.body(), send.statusCode(), "删除成绩失败");
            }

            final RawResponse r = GSON.fromJson(send.body(), RawResponse.class);
            ApiUtil.ensureApiSuccess(r, "删除成绩失败");
            final JsonObject data = r.getData().getAsJsonObject();
        } catch (IOException | InterruptedException e) {
            throw requestFailure(e);
        }
    }

    public static Response<Base64Bytes> getScoreResponse(String scoreId) {
        return getBase64BytesResponse("/scores/" + scoreId, "获取成绩失败", null);
    }

    public static Response<Base64Bytes> getScoreAnalyzeResponse(String scoreId) {
        return getBase64BytesResponse("/scores/" + scoreId + "/analysis", "获取成绩分析失败", null);
    }

    public static Response<Base64Bytes> getMissVisualizeResponse(String scoreId, int index) {
        return getBase64BytesResponse("/scores/" + scoreId + "/misses/" + index + "/visualize", "获取Miss可视化失败", null);
    }

    public static Response<Base64Bytes> getReplayClipResponse(String scoreId, SnapshotSelection selection,
                                                              xyz.zcraft.seira.command.parse.ReplayWindow window) {
        return getBase64BytesResponse("/scores/" + scoreId + "/clip?" + selection.queryString() + "&" + window.queryString(), "获取回放动图失败", null);
    }

    public static Response<Base64Bytes> getReplaySnapshotResponse(String scoreId, SnapshotSelection selection) {
        return getBase64BytesResponse("/scores/" + scoreId + "/snapshot?" + selection.queryString(), "获取回放快照失败", null);
    }

    private static Response<Base64Bytes> getBase64BytesResponse(String query, String failMessage, @Nullable String postBody) {
        try {
            var builder = requestBuilder()
                    .uri(URI.create(ENDPOINT + query));

            if (postBody != null) {
                builder = builder.POST(HttpRequest.BodyPublishers.ofString(postBody));
            } else {
                builder = builder.GET();
            }

            final HttpResponse<byte[]> send = CLIENT.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());

            if (send.statusCode() != 200) {
                throw ApiUtil.parseHttpError(send.body(), send.statusCode(), failMessage);
            }

            byte[] imageBytes = send.body();

            return Response.<Base64Bytes>fromHeaders(send.headers())
                    .content(new Base64Bytes(imageBytes))
                    .build();
        } catch (IOException | InterruptedException e) {
            throw requestFailure(e);
        }
    }

    public static Response<?> getLookupBeatmapsetResponse(long beatmapsetId, String auth) {
        try {
            final String query = "/beatmapsets/lookup?ms=" + beatmapsetId;

            HttpRequest localRequest = withOsuAuthorization(requestBuilder(), auth)
                    .uri(URI.create(ENDPOINT + query))
                    .GET()
                    .build();

            final HttpResponse<String> send = CLIENT.send(localRequest, HttpResponse.BodyHandlers.ofString());

            if (send.statusCode() != 200) {
                throw ApiUtil.parseHttpError(send.body(), send.statusCode(), "获取谱面集失败");
            }

            final RawResponse rawResponse = GSON.fromJson(send.body(), RawResponse.class);
            ApiUtil.ensureApiSuccess(rawResponse, "查找谱面集失败");
            final JsonObject data = rawResponse.getData().getAsJsonObject();

            return Response.<Void>fromHeaders(send.headers())
                    .beatmapsetId(data.get("beatmapset_id").getAsString())
                    .build();
        } catch (IOException | InterruptedException e) {
            throw requestFailure(e);
        }
    }

    public static Response<List<SearchResultItem>> searchBeatmapSetResponse(SearchQuery query) {
        try {
            HttpRequest localRequest = requestBuilder()
                    .uri(URI.create(ENDPOINT + "/beatmapsets/search?" + "q=" + URLEncoder.encode(query.query(), StandardCharsets.UTF_8)))
                    .GET()
                    .build();

            final var send = CLIENT.send(localRequest, HttpResponse.BodyHandlers.ofString());

            if (send.statusCode() != 200) {
                throw ApiUtil.parseHttpError(send.body(), send.statusCode(), "搜索谱面集失败");
            }

            final RawResponse rawResponse = GSON.fromJson(send.body(), RawResponse.class);
            ApiUtil.ensureApiSuccess(rawResponse, "搜索谱面集失败");
            final JsonArray data = ApiUtil.requireResultArray(rawResponse, "搜索谱面集响应缺少结果数组");

            final LinkedList<SearchResultItem> items = new LinkedList<>();

            data.forEach(item -> items.add(GSON.fromJson(item, SearchResultItem.class)));

            return Response.<List<SearchResultItem>>fromHeaders(send.headers())
                    .content(items)
                    .build();
        } catch (IOException | InterruptedException e) {
            throw requestFailure(e);
        }
    }

    public static List<BatchSearchResult> searchBeatmapSetBatch(List<BatchSearchQuery> queries) {
        JsonObject payload = new JsonObject();
        payload.add("queries", GSON.toJsonTree(queries));
        try {
            HttpRequest localRequest = requestBuilder()
                    .uri(URI.create(ENDPOINT + "/beatmapsets/search/batch"))
                    .POST(HttpRequest.BodyPublishers.ofString(payload.toString()))
                    .build();

            final var send = CLIENT.send(localRequest, HttpResponse.BodyHandlers.ofString());

            if (send.statusCode() != 200) {
                throw ApiUtil.parseHttpError(send.body(), send.statusCode(), "搜索谱面集失败");
            }

            final RawResponse rawResponse = GSON.fromJson(send.body(), RawResponse.class);
            ApiUtil.ensureApiSuccess(rawResponse, "搜索谱面集失败");
            final JsonArray data = ApiUtil.requireResultArray(rawResponse, "搜索谱面集响应缺少结果数组");

            final LinkedList<BatchSearchResult> items = new LinkedList<>();

            data.forEach(item -> items.add(GSON.fromJson(item, BatchSearchResult.class)));

            return items;
        } catch (IOException | InterruptedException e) {
            throw requestFailure(e);
        }
    }

    public static int enqueueMetaUpdate(List<BatchSearchQuery> queries) {
        JsonObject payload = new JsonObject();
        payload.add("queries", GSON.toJsonTree(queries));
        try {
            HttpRequest localRequest = requestBuilder()
                    .uri(URI.create(ENDPOINT + "/beatmapsets/search/update"))
                    .POST(HttpRequest.BodyPublishers.ofString(payload.toString()))
                    .build();

            final var send = CLIENT.send(localRequest, HttpResponse.BodyHandlers.ofString());

            if (send.statusCode() != 200) {
                throw ApiUtil.parseHttpError(send.body(), send.statusCode(), "搜索谱面集失败");
            }

            final RawResponse rawResponse = GSON.fromJson(send.body(), RawResponse.class);
            ApiUtil.ensureApiSuccess(rawResponse, "搜索谱面集失败");
            return rawResponse.getData().getAsJsonObject().get("count").getAsInt();
        } catch (IOException | InterruptedException e) {
            throw requestFailure(e);
        }
    }

    public static ReplayTaskInfo createObscuredReplayRenderTask(long scoreId, QqUploadRequest qqUpload, String skinName) {
        if (scoreId <= 0) {
            throw new IllegalArgumentException("成绩ID必须为正整数");
        }

        TimeDurationParser.TimeRange timeRange = getScoreHighlight(scoreId, 10);
        String skin = skinName == null ? "default" : skinName;
        HttpRequest request = requestBuilder()
                .uri(URI.create(ENDPOINT + "/replays/renders/score/" + scoreId
                        + "?obscured=true" + timeRange.toQueryString()
                        + "&skin=" + URLEncoder.encode(skin, StandardCharsets.UTF_8)))
                .header("Content-Type", "application/json")
                .POST(renderRequestBody(qqUpload))
                .build();

        return getReplayTaskInfo(request);
    }

    public static RandomScore getRandomScore() {
        HttpRequest request = requestBuilder()
                .uri(URI.create(ENDPOINT + "/scores/random?min_rank=500000"))
                .GET()
                .build();
        return requestRandomScore(request);
    }

    public static String getRandomScoreWeight(Long userId, JsonObject weights, boolean all) {
        try {
            JsonObject body = new JsonObject();

            body.add("weight_factor", weights);

            HttpRequest request = requestBuilder()
                    .uri(URI.create(ENDPOINT + "/scores/random/users/" + userId + "/weights?all=" + all))
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
                    .build();

            HttpResponse<String> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
            if (ApiUtil.codeNotOk(response.statusCode())) {
                throw ApiUtil.parseHttpError(response.body(), response.statusCode(), "获取成绩权重失败");
            }

            RawResponse payload = GSON.fromJson(response.body(), RawResponse.class);
            ApiUtil.ensureApiSuccess(payload, "获取成绩权重失败");

            return payload.getData().getAsString();
        } catch (IOException e) {
            throw requestFailure(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("成绩权重请求被中断", e);
        }
    }

    public static RandomScore getRandomScoreFromUsers(List<Long> uids, JsonObject weights) {
        JsonObject body = new JsonObject();
        final JsonArray uidsArray = new JsonArray();
        for (Long uid : uids) {
            uidsArray.add(uid);
        }

        body.add("uids", uidsArray);
        body.add("weight_factor", weights);

        HttpRequest request = requestBuilder()
                .uri(URI.create(ENDPOINT + "/scores/random/users"))
                .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
                .build();

        return requestRandomScore(request);
    }

    private static RandomScore requestRandomScore(HttpRequest request) {
        try {
            HttpResponse<String> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
            if (ApiUtil.codeNotOk(response.statusCode())) {
                throw ApiUtil.parseHttpError(response.body(), response.statusCode(), "获取随机成绩失败");
            }

            RawResponse payload = GSON.fromJson(response.body(), RawResponse.class);
            ApiUtil.ensureApiSuccess(payload, "获取随机成绩失败");
            JsonObject data = ApiUtil.requireDataObject(payload, "随机成绩响应缺少data");
            if (!data.has("user") || !data.get("user").isJsonObject()
                    || !data.has("score") || !data.get("score").isJsonObject()) {
                throw new RuntimeException("随机成绩响应缺少用户或成绩数据");
            }

            return new RandomScore(
                    GSON.fromJson(data.getAsJsonObject("user"), UserExtended.class),
                    GSON.fromJson(data.getAsJsonObject("score"), Score.class),
                    data.get("best_index").getAsInt(),
                    data.get("diff").getAsString()
            );
        } catch (IOException e) {
            throw requestFailure(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("随机成绩请求被中断", e);
        }
    }

    public static ReplayTaskInfo createBeatmapPreviewTask(long beatmapId, String mods, TimeDurationParser.TimeRange range,
                                                          QqUploadRequest qqUpload, String skin) {
        JsonObject body = new JsonObject();
        if (mods != null && !mods.isBlank()) {
            body.addProperty("mods", mods);
        }
        if (qqUpload != null) {
            body.add("qqUpload", GSON.toJsonTree(qqUpload));
        }

        String rangeQuery = range == null
                ? ""
                : range == TimeDurationParser.TimeRange.ALL ? "&start=0" : range.toQueryString();

        String safeSkin = skin == null ? "default" : skin;
        HttpRequest request = requestBuilder()
                .uri(URI.create(ENDPOINT + "/replays/renders/preview/" + beatmapId
                        + "?skin=" + URLEncoder.encode(safeSkin, StandardCharsets.UTF_8) + rangeQuery))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
                .build();
        return getReplayTaskInfo(request);
    }

    public static ReplayTaskInfo createReplayShowcaseTask(long beatmapId, String[] scoreTargets,
                                                          QqUploadRequest qqUpload, String skin) {
        scoreTargets = scoreTargets == null ? new String[0] : scoreTargets;

        if (scoreTargets.length == 0) {
            throw new RuntimeException("同屏回放需要至少一个ID。");
        }

        JsonObject body = GSON.toJsonTree(Map.of("ids", scoreTargets)).getAsJsonObject();
        if (qqUpload != null) {
            body.add("qqUpload", GSON.toJsonTree(qqUpload));
        }
        String safeSkin = skin == null ? "default" : skin;
        HttpRequest request = requestBuilder()
                .uri(URI.create(ENDPOINT + "/replays/renders/showcase/" + beatmapId + "?skin=" + URLEncoder.encode(safeSkin, StandardCharsets.UTF_8)))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
                .build();

        return getReplayTaskInfo(request);
    }

    public static ReplayRenderResult waitReplayVideo(String taskId, long timeout) {
        FileInfo qqFile = waitReplayDone(taskId, timeout);
        return new ReplayRenderResult(
                ENDPOINT + "/replays/" + taskId + "/video/replay.mp4", taskId, qqFile);
    }

    public static ReplayTaskInfo createReplayRenderTask(String scoreId,
                                                        TimeDurationParser.TimeRange timeRange,
                                                        QqUploadRequest qqUpload, String skin) {
        if (timeRange == null) {
            timeRange = getScoreHighlight(scoreId, 5);
        }

        if (skin == null) skin = "default";

        String rangeQuery = timeRange.toQueryString();
        if (rangeQuery.startsWith("&")) {
            rangeQuery = rangeQuery.substring(1);
        }
        HttpRequest request = requestBuilder()
                .uri(URI.create(ENDPOINT + "/replays/renders/score/" + scoreId + "?"
                        + (rangeQuery.isEmpty() ? "" : rangeQuery + "&")
                        + "skin=" + URLEncoder.encode(skin, StandardCharsets.UTF_8)))
                .header("Content-Type", "application/json")
                .POST(renderRequestBody(qqUpload))
                .build();

        return getReplayTaskInfo(request);
    }

    @SuppressWarnings("SameParameterValue")
    private static TimeDurationParser.TimeRange getScoreHighlight(long scoreId, int extend) {
        return getScoreHighlight(String.valueOf(scoreId), extend);
    }

    private static TimeDurationParser.TimeRange getScoreHighlight(String scoreId, int extend) {
        try {
            HttpRequest localRequest = requestBuilder()
                    .uri(URI.create(ENDPOINT + "/scores/" + scoreId + "/highlight"))
                    .GET()
                    .build();

            final var send = CLIENT.send(localRequest, HttpResponse.BodyHandlers.ofString());

            if (send.statusCode() != 200) {
                throw ApiUtil.parseHttpError(send.body(), send.statusCode(), "高光获取失败");
            }

            final RawResponse rawResponse = GSON.fromJson(send.body(), RawResponse.class);
            ApiUtil.ensureApiSuccess(rawResponse, "高光获取失败");
            final JsonObject data = rawResponse.getData().getAsJsonObject();

            return new TimeDurationParser.TimeRange(
                    Math.max(0, (int) (data.get("start").getAsLong() / 1000) - extend),
                    (int) (data.get("end").getAsLong() / 1000) + extend
            );
        } catch (IOException | InterruptedException e) {
            throw requestFailure(e);
        }
    }

    public static long lookupBeatmapInSet(long setId, long index, String auth) {
        return lookupTargetData("/beatmaps/lookup?ms=" + setId + "&i=" + index, auth, "查找谱面失败")
                .get("beatmap_id").getAsLong();
    }

    public static long lookupMultiplayerBeatmap(String auth) {
        return lookupMultiplayerBeatmap(null, auth);
    }

    public static long lookupMultiplayerBeatmap(String roomId, String auth) {
        return lookupTargetData("/beatmaps/lookup?of=mp" + MultiplayerRoomQuery.query(roomId), auth, "查找谱面失败")
                .get("beatmap_id").getAsLong();
    }

    public static long lookupPlayerScoreBeatmap(long uid, String list, long index, String auth) {
        if (!List.of("rs", "rp", "bp").contains(list)) throw new IllegalArgumentException("Invalid score list");
        return lookupTargetData("/beatmaps/lookup?of=" + list + "&u=" + uid + "&i=" + index,
                auth, "查找谱面失败").get("beatmap_id").getAsLong();
    }

    public static long lookupMultiplayerBeatmapset(String auth) {
        return lookupMultiplayerBeatmapset(null, auth);
    }

    public static long lookupMultiplayerBeatmapset(String roomId, String auth) {
        return lookupTargetData("/beatmapsets/lookup?of=mp" + MultiplayerRoomQuery.query(roomId), auth, "查找谱面集失败")
                .get("beatmapset_id").getAsLong();
    }

    public static long lookupBeatmapsetForBeatmap(long beatmapId, String auth) {
        return lookupTargetData("/beatmapsets/lookup?m=" + beatmapId, auth, "查找谱面集失败")
                .get("beatmapset_id").getAsLong();
    }

    public static String lookupPlayerScore(long uid, String list, long index, List<String> filters, String mod) {
        if (!List.of("rs", "rp", "bp", "bd").contains(list)) throw new IllegalArgumentException("Invalid score list");
        return lookupScore("/scores/lookup?of=" + list + "&i=" + index + "&u=" + uid, filters, mod);
    }

    public static String lookupBeatmapScore(long beatmapId, long uid, List<String> filters, String mod) {
        return lookupScore("/scores/lookup?m=" + beatmapId + "&u=" + uid, filters, mod);
    }

    public static String lookupBeatmapsetScore(long setId, long index, long uid, List<String> filters, String mod) {
        return lookupScore("/scores/lookup?ms=" + setId + "&i=" + index + "&u=" + uid, filters, mod);
    }

    private static String lookupScore(String query, List<String> filters, String mod) {
        return lookupTargetData(query + encodeScoreFilters(filters)
                        + (mod == null ? "" : "&mod=" + URLEncoder.encode(mod, StandardCharsets.UTF_8)),
                null, "获取成绩失败").get("score_id").getAsString();
    }

    private static JsonObject lookupTargetData(String query, String auth, String error) {
        try {
            var request = requestBuilder().uri(URI.create(ENDPOINT + query)).GET();
            if (auth != null) withOsuAuthorization(request, auth);
            var response = CLIENT.send(request.build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200)
                throw ApiUtil.parseHttpError(response.body(), response.statusCode(), error);
            RawResponse payload = GSON.fromJson(response.body(), RawResponse.class);
            ApiUtil.ensureApiSuccess(payload, error);
            return ApiUtil.requireDataObject(payload, error);
        } catch (IOException | InterruptedException e) {
            throw requestFailure(e);
        }
    }

    public static long getScoreBeatmapId(String scoreId) {
        return lookupScoreData(scoreId).get("beatmap_id").getAsLong();
    }

    private static JsonObject lookupScoreData(String scoreId) {
        try {
            HttpRequest request = requestBuilder()
                    .uri(URI.create(ENDPOINT + "/scores/lookup?s=" + scoreId))
                    .GET()
                    .build();
            HttpResponse<String> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                throw ApiUtil.parseHttpError(response.body(), response.statusCode(), "获取本地成绩信息失败");
            }
            RawResponse payload = GSON.fromJson(response.body(), RawResponse.class);
            ApiUtil.ensureApiSuccess(payload, "获取本地成绩信息失败");
            return ApiUtil.requireDataObject(payload, "本地成绩响应缺少data");
        } catch (IOException | InterruptedException e) {
            throw requestFailure(e);
        }
    }

    @NotNull
    private static ReplayTaskInfo getReplayTaskInfo(HttpRequest request) {
        try {
            HttpResponse<String> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
            RawResponse payload = GSON.fromJson(response.body(), RawResponse.class);
            if (ApiUtil.codeNotOk(response.statusCode())) {
                throw ApiUtil.parseHttpError(response.body(), response.statusCode(), "回放渲染请求失败");
            }

            ApiUtil.ensureApiSuccess(payload, "回放渲染请求失败");

            JsonObject data = ApiUtil.requireDataObject(payload, "回放渲染请求缺少任务信息");

            if (!data.has("id") || data.get("id").isJsonNull()) {
                throw new RuntimeException("回放渲染请求缺少任务ID");
            }

            String taskId = data.get("id").getAsString();

            String status = data.has("status") && !data.get("status").isJsonNull()
                    ? data.get("status").getAsString()
                    : null;

            Integer position = data.has("position") && !data.get("position").isJsonNull()
                    ? data.get("position").getAsInt()
                    : null;

            final BeatmapExtended beatmap = GSON.fromJson(data.get("beatmap"), BeatmapExtended.class);

            Double start = data.has("start") && !data.get("start").isJsonNull() ? data.get("start").getAsDouble() : null;
            Double end = data.has("end") && !data.get("end").isJsonNull() ? data.get("end").getAsDouble() : null;
            String mods = data.has("mods") && !data.get("mods").isJsonNull() ? data.get("mods").getAsString() : null;
            String selection = data.has("selection") && !data.get("selection").isJsonNull() ? data.get("selection").getAsString() : null;

            return new ReplayTaskInfo(
                    taskId, status, position, beatmap, data.getAsJsonArray("scores"), start, end, mods, selection);
        } catch (IOException e) {
            throw requestFailure(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Replay render request interrupted", e);
        }
    }

    private static FileInfo waitReplayDone(String taskId, long timeout) {
        final long start = System.currentTimeMillis();
        for (int attempt = 1; attempt <= REPLAY_MAX_POLL_ATTEMPTS; attempt++) {
            JsonObject statusData = getReplayStatus(taskId);
            String status = statusData.get("status").getAsString();
            if ("done".equalsIgnoreCase(status)) {
                return statusData.has("qqFile") && statusData.get("qqFile").isJsonObject()
                        ? GSON.fromJson(statusData.getAsJsonObject("qqFile"), FileInfo.class)
                        : null;
            }
            if ("failed".equalsIgnoreCase(status)
                    || "timeout".equalsIgnoreCase(status)
                    || "canceled".equalsIgnoreCase(status)) {
                String error = statusData.has("error") && !statusData.get("error").isJsonNull()
                        ? statusData.get("error").getAsString()
                        : null;
                throw new ReplayRenderException(status, error);
            }
            if (timeout > 0 && System.currentTimeMillis() - start > timeout) {
                throw new RuntimeException("回放渲染超时，请稍后重试。");
            }
            try {
                Thread.sleep(REPLAY_POLL_INTERVAL_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RuntimeException("Replay status polling interrupted", e);
            }
        }

        throw new RuntimeException("回放渲染超时，请稍后重试。");
    }

    private static JsonObject getReplayStatus(String taskId) {
        try {
            HttpRequest request = requestBuilder()
                    .uri(URI.create(ENDPOINT + "/replays/" + taskId + "/status"))
                    .GET()
                    .build();
            HttpResponse<String> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
            RawResponse payload = GSON.fromJson(response.body(), RawResponse.class);
            if (ApiUtil.codeNotOk(response.statusCode())) {
                throw ApiUtil.parseHttpError(response.body(), response.statusCode(), "查询回放渲染状态失败");
            }
            ApiUtil.ensureApiSuccess(payload, "查询回放渲染状态失败");
            JsonObject data = ApiUtil.requireDataObject(payload, "回放渲染状态响应缺少data");
            if (!data.has("status") || data.get("status").isJsonNull()) {
                throw new RuntimeException("回放渲染状态响应缺少status");
            }
            return data;
        } catch (IOException e) {
            throw requestFailure(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Replay status request interrupted", e);
        }
    }

    private static HttpRequest.BodyPublisher renderRequestBody(QqUploadRequest qqUpload) {
        if (qqUpload == null) {
            return HttpRequest.BodyPublishers.noBody();
        }
        JsonObject body = new JsonObject();
        body.add("qqUpload", GSON.toJsonTree(qqUpload));
        return HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8);
    }

    public static RenderStat getRenderStat(String jobId) {
        try {
            HttpRequest request = requestBuilder()
                    .uri(URI.create(ENDPOINT + "/replays/" + jobId + "/status"))
                    .GET()
                    .build();

            final HttpResponse<String> send = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());

            if (send.statusCode() != 200) {
                throw ApiUtil.parseHttpError(send.body(), send.statusCode(), "获取渲染进度失败");
            }

            final RawResponse r = GSON.fromJson(send.body(), RawResponse.class);
            ApiUtil.ensureApiSuccess(r, "获取渲染进度失败");
            final JsonObject data = r.getData().getAsJsonObject();

            return GSON.fromJson(data, RenderStat.class);
        } catch (IOException | InterruptedException e) {
            throw requestFailure(e);
        }
    }

    public static RenderStat cancelReplayRender(String jobId) {
        try {
            HttpRequest request = requestBuilder()
                    .uri(URI.create(ENDPOINT + "/replays/" + jobId + "/cancel"))
                    .POST(HttpRequest.BodyPublishers.noBody())
                    .build();

            HttpResponse<String> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
            if (ApiUtil.codeNotOk(response.statusCode())) {
                throw ApiUtil.parseHttpError(response.body(), response.statusCode(), "取消回放渲染失败");
            }
            RawResponse payload = GSON.fromJson(response.body(), RawResponse.class);
            ApiUtil.ensureApiSuccess(payload, "取消回放渲染失败");
            return GSON.fromJson(ApiUtil.requireDataObject(payload, "取消回放渲染响应缺少data"), RenderStat.class);
        } catch (IOException e) {
            throw requestFailure(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Replay cancellation request interrupted", e);
        }
    }

    public static ServerStatus getServerStatus() {
        boolean oStella = false;
        boolean osu = false;
        String oStellaVersion = null;
        int allWorkers = 0;
        int onlineWorkers = 0;
        try {
            HttpRequest request = requestBuilder()
                    .uri(URI.create(ENDPOINT + "/health"))
                    .GET()
                    .build();

            final HttpResponse<String> send = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
            final RawResponse rawResponse = GSON.fromJson(send.body(), RawResponse.class);
            if (send.statusCode() == 200
                    && send.body() != null
                    && rawResponse != null
                    && rawResponse.isSuccess()) {
                oStella = true;

                final JsonElement rawResponseData = rawResponse.getData();
                if (rawResponseData != null && rawResponseData.isJsonObject()) {
                    JsonObject data = rawResponseData.getAsJsonObject();

                    oStellaVersion = data.get("ostella_version").getAsString();
                    if (data.has("osu_api") && !data.get("osu_api").isJsonNull()) {
                        osu = data.get("osu_api").getAsBoolean();
                    }
                    if (data.has("all_render_workers") && !data.get("all_render_workers").isJsonNull()) {
                        allWorkers = data.get("all_render_workers").getAsInt();
                    }
                    if (data.has("online_render_workers") && !data.get("online_render_workers").isJsonNull()) {
                        onlineWorkers = data.get("online_render_workers").getAsInt();
                    }
                }
            }
        } catch (Exception _) {
        }

        return new ServerStatus(true, oStella, oStellaVersion, allWorkers, onlineWorkers, osu);
    }

    public static Response<List<MissData>> getScoreMissesResponse(String scoreId) {
        try {
            HttpRequest request = requestBuilder()
                    .uri(URI.create(ENDPOINT + "/scores/" + scoreId + "/misses"))
                    .GET()
                    .build();

            final HttpResponse<String> send = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());

            if (send.statusCode() != 200) {
                throw ApiUtil.parseHttpError(send.body(), send.statusCode(), "获取 Miss 数据失败");
            }

            final RawResponse r = GSON.fromJson(send.body(), RawResponse.class);
            ApiUtil.ensureApiSuccess(r, "获取 Miss 数据失败");
            final JsonArray data = ApiUtil.requireResultArray(r, "获取 Miss 数据响应缺少结果数组");

            List<MissData> misses = new LinkedList<>();
            for (JsonElement datum : data) {
                final JsonObject obj = datum.getAsJsonObject();
                misses.add(new MissData(
                        obj.get("index").getAsInt(),
                        obj.get("time").getAsLong(),
                        MissData.Type.valueOf(obj.get("type").getAsString())
                ));
            }

            return Response.<List<MissData>>fromHeaders(send.headers())
                    .content(misses)
                    .build();
        } catch (IOException | InterruptedException e) {
            throw requestFailure(e);
        }
    }

    public static long resolveUid(String player) {
        if (player == null || player.isBlank()) throw new ResolutionException("无法识别指定的玩家");
        try {
            long uid = Long.parseLong(player);
            if (uid > 0) return uid;
        } catch (NumberFormatException ignored) {
        }
        return lookupUser(player).getContent().getId();
    }

    public static long getUserRank(long uid) {
        try {
            HttpRequest request = requestBuilder()
                    .uri(URI.create(ENDPOINT + "/users/" + uid + "/rank"))
                    .header("Content-Type", "application/json")
                    .GET()
                    .build();

            final HttpResponse<String> send = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());

            if (send.statusCode() != 200) {
                throw ApiUtil.parseHttpError(send.body(), send.statusCode(), "获取玩家Rank失败");
            }

            final RawResponse response = GSON.fromJson(send.body(), RawResponse.class);
            ApiUtil.ensureApiSuccess(response, "获取玩家Rank失败");
            final JsonObject data = ApiUtil.requireDataObject(response, "获取玩家Rank响应缺少用户数据");
            return data.get("global_rank").getAsLong();
        } catch (IOException e) {
            throw requestFailure(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("获取玩家Rank请求被中断", e);
        }
    }

    public static Response<User> lookupUser(String username) {
        try {
            HttpRequest request = requestBuilder()
                    .uri(URI.create(ENDPOINT + "/users/lookup"))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(
                            GSON.toJsonTree(Map.of("user_name", username)).toString()
                    ))
                    .build();

            final HttpResponse<String> send = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());

            if (send.statusCode() != 200) {
                throw ApiUtil.parseHttpError(send.body(), send.statusCode(), "查找玩家失败");
            }

            final RawResponse response = GSON.fromJson(send.body(), RawResponse.class);
            ApiUtil.ensureApiSuccess(response, "查找玩家失败");
            final JsonObject data = ApiUtil.requireDataObject(response, "未找到玩家");

            return Response.<User>fromHeaders(send.headers())
                    .content(GSON.fromJson(data, User.class))
                    .build();
        } catch (IOException e) {
            throw requestFailure(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("查找玩家请求被中断", e);
        }
    }

    public static List<User> getUsers(List<Long> u) {
        Duration timeout = Duration.ofMinutes(5);
        try {
            HttpRequest request = requestBuilder()
                    .uri(URI.create(ENDPOINT + "/users"))
                    .timeout(timeout)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(GSON.toJsonTree(Map.of("ids", u)).toString()))
                    .build();

            final HttpResponse<String> send = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());

            if (send.statusCode() != 200) {
                throw ApiUtil.parseHttpError(send.body(), send.statusCode(), "获取用户信息失败");
            }

            final RawResponse r = GSON.fromJson(send.body(), RawResponse.class);
            ApiUtil.ensureApiSuccess(r, "获取用户信息失败");
            final JsonArray data = ApiUtil.requireResultArray(r, "获取用户信息响应缺少结果数组");

            List<User> users = new LinkedList<>();
            for (JsonElement datum : data) {
                users.add(GSON.fromJson(datum, User.class));
            }

            return users;
        } catch (IOException | InterruptedException e) {
            throw requestFailure(e);
        }
    }

    public static Set<String> listReplaySkins() {
        try {
            HttpRequest request = requestBuilder()
                    .uri(URI.create(ENDPOINT + "/replays/skins"))
                    .timeout(Duration.ofSeconds(5))
                    .header("Content-Type", "application/json")
                    .GET()
                    .build();

            final HttpResponse<String> send = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());

            if (send.statusCode() != 200) {
                throw ApiUtil.parseHttpError(send.body(), send.statusCode(), "获取皮肤失败");
            }

            final RawResponse r = GSON.fromJson(send.body(), RawResponse.class);
            ApiUtil.ensureApiSuccess(r, "获取皮肤失败");
            final JsonArray data = r.getData().getAsJsonObject().get("skins").getAsJsonArray();

            Set<String> skins = new HashSet<>();
            for (JsonElement datum : data) {
                skins.add(datum.getAsString());
            }

            return skins;
        } catch (IOException | InterruptedException e) {
            throw requestFailure(e);
        }
    }

    public static ReplayUploadInfo uploadReplay(byte[] replayBytes, Long userId) {
        try {
            HttpRequest request = requestBuilder()
                    .uri(URI.create(ENDPOINT + "/replays/upload" + (userId != null ? "?user=" + userId : "")))
                    .POST(HttpRequest.BodyPublishers.ofByteArray(replayBytes))
                    .build();

            final HttpResponse<String> send = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());

            if (send.statusCode() != 200 && send.statusCode() != 404) {
                throw ApiUtil.parseHttpError(send.body(), send.statusCode(), "回放上传失败");
            }

            final RawResponse r = GSON.fromJson(send.body(), RawResponse.class);

            if (send.statusCode() == 404) {
                final Integer errCode = r != null ? ApiUtil.extractErrorCode(r) : null;
                if (errCode != null && errCode == ErrorCode.NO_SCORE_FOUND.getCode()) {
                    throw new ApiRequestException(ErrorCode.NO_SCORE_FOUND.getCode(), "回放上传失败：无法获取对应的成绩", "");
                }
            }

            ApiUtil.ensureApiSuccess(r, "回放上传失败");

            return GSON.fromJson(r.getData().getAsJsonObject(), ReplayUploadInfo.class);
        } catch (IOException | InterruptedException e) {
            throw requestFailure(e);
        }
    }

    private static RuntimeException requestFailure(Exception exception) {
        if (exception instanceof InterruptedException) {
            Thread.currentThread().interrupt();
        }
        return new RuntimeException(exception);
    }

    public record UserHistory(UserExtended user, List<UserStatRecord> history) {
    }

    public record BatchSearchQuery(String title, String artist) {
    }

    public record BatchSearchResult(String title, String artist, String status, List<Match> matches,
                                    boolean truncated) {
        public record Match(Metadata beatmapset, double score, String reason, boolean exact) {
        }

        public record Metadata(long id, String artist, String artistUnicode, String title,
                               String titleUnicode, String status, long playCount, long favouriteCount) {
        }
    }

    public record ServerStatus(boolean gateway, boolean oStella, String oStellaVersion,
                               int allWorkers, int onlineWorkers, boolean osu) {
    }

    public record ReplayRenderResult(String videoUrl, String taskId, FileInfo qqFile) {
        @SuppressWarnings("unused")
        public ReplayRenderResult(String videoUrl, String taskId) {
            this(videoUrl, taskId, null);
        }
    }

    public record ReplayTaskInfo(
            String taskId,
            String status,
            Integer position,
            BeatmapExtended beatmap,
            JsonArray scores,
            Double start,
            Double end,
            String mods,
            String selection
    ) {
    }
}
