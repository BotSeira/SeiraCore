package xyz.zcraft.seira.command.handler;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import xyz.zcraft.osu.model.Mod;
import xyz.zcraft.osu.parser.data.ScoreAttributes;
import xyz.zcraft.osu.parser.data.ScoreState;
import xyz.zcraft.osu.parser.data.beatmap.DifficultyAttributes;
import xyz.zcraft.seira.addpp.AddPpApi;
import xyz.zcraft.seira.command.CapturingReplyChannel;
import xyz.zcraft.seira.command.Context;
import xyz.zcraft.seira.command.TargetHistory;
import xyz.zcraft.seira.command.parse.Resolver;
import xyz.zcraft.seira.command.parse.TargetInput;
import xyz.zcraft.seira.command.parse.TargetResolver;
import xyz.zcraft.seira.command.reply.CommandUsage;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class AddPpCommandHandlerTest {
    private static final String SENDER_ID = "SENDER00000000000000000000000000";
    private static final String MENTION_ID = "0123456789ABCDEF0123456789ABCDEF";
    private static final String MENTION_TOKEN = "<@" + MENTION_ID + ">";
    private static final long SENDER_UID = 1001L;
    private static final long MENTION_UID = 2002L;
    private static final long PEPPY_UID = 2L;
    private static final Gson GSON = new Gson();

    private HttpServer server;
    private String endpoint;
    private List<RecordedRequest> requests;

    @BeforeEach
    void setUp() throws IOException {
        requests = new ArrayList<>();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/users/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            requests.add(new RecordedRequest(exchange.getRequestMethod(), path, GSON.fromJson(body, JsonObject.class)));

            long uid = Long.parseLong(path.split("/")[2]);
            byte[] response = GSON.toJson(Map.of(
                    "success", true,
                    "data", sampleResult(uid)
            )).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        endpoint = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void formatDisplaysScoreComboBeforeBeatmapMaxCombo() {
        String formatted = AddPpCommandHandler.format(sampleResult(SENDER_UID));

        assertTrue(formatted.contains("500x/1000x"), formatted);
        assertFalse(formatted.contains("1000x/500x"), formatted);
        assertTrue(formatted.contains("+HD · 6.50★"), formatted);
        assertTrue(formatted.contains("98.5000%"), formatted);
        assertTrue(formatted.contains("300/100/50/Miss：490/8/1/1"), formatted);
    }

    @Test
    void unboundUserRawPpRepliesNoBindWithoutNpe() {
        CapturingReplyChannel channel = new CapturingReplyChannel();
        TargetHistory history = new TargetHistory();
        AddPpCommandHandler handler = createHandler(Map.of(), Map.of(), history);

        handler.handleAddPp(context("500").withReplies(channel));

        assertEquals(1, channel.replies().size());
        assertTrue(channel.replies().getFirst().contains(CommandUsage.NO_BIND), channel.replies().getFirst());
        assertTrue(requests.isEmpty());
    }

    @Test
    void unboundUserMapPpRepliesNoBindWithoutRequestOrHistoryUpdate() {
        CapturingReplyChannel channel = new CapturingReplyChannel();
        TargetHistory history = new TargetHistory();
        AddPpCommandHandler handler = createHandler(Map.of(), Map.of(), history);
        Context ctx = context("m123456").withReplies(channel);

        handler.handleAddPp(ctx);

        assertEquals(1, channel.replies().size());
        assertTrue(channel.replies().getFirst().contains(CommandUsage.NO_BIND), channel.replies().getFirst());
        assertTrue(requests.isEmpty());
        assertNull(history.get(ctx));
    }

    @Test
    void boundUserMapPpParsesMapIdConditionsAndUpdatesHistory() {
        CapturingReplyChannel channel = new CapturingReplyChannel();
        TargetHistory history = new TargetHistory();
        AddPpCommandHandler handler = createHandler(Map.of(SENDER_ID, SENDER_UID), Map.of(), history);
        Context ctx = context("m123456", "HD", "98%", "FC").withReplies(channel);

        handler.handleAddPp(ctx);

        assertEquals(1, requests.size());
        RecordedRequest req = requests.getFirst();
        assertEquals("POST", req.method());
        assertEquals("/users/" + SENDER_UID + "/addpp", req.path());
        assertEquals(123456L, req.body().get("beatmapId").getAsLong());
        assertEquals(List.of("HD", "98%", "FC"), toStringList(req.body().getAsJsonArray("conditions")));
        assertNotNull(history.get(ctx));
        assertEquals(123456L, history.get(ctx).beatmapId());
        assertTrue(channel.replies().getFirst().contains("500x/1000x"), channel.replies().getFirst());
    }

    @Test
    void unboundSenderWithLeadingMentionAndMapIdResolvesMentionedUser() {
        CapturingReplyChannel channel = new CapturingReplyChannel();
        TargetHistory history = new TargetHistory();
        AddPpCommandHandler handler = createHandler(Map.of(MENTION_ID, MENTION_UID), Map.of(), history);
        Context ctx = context(MENTION_TOKEN, "m123456", "HD", "98%").withReplies(channel);

        handler.handleAddPp(ctx);

        assertEquals(1, requests.size());
        RecordedRequest req = requests.getFirst();
        assertEquals("/users/" + MENTION_UID + "/addpp", req.path());
        assertEquals(123456L, req.body().get("beatmapId").getAsLong());
        assertEquals(List.of("HD", "98%"), toStringList(req.body().getAsJsonArray("conditions")));
    }

    @Test
    void unboundSenderWithPlainUsernameAndMapIdResolvesUsername() {
        CapturingReplyChannel channel = new CapturingReplyChannel();
        TargetHistory history = new TargetHistory();
        AddPpCommandHandler handler = createHandler(Map.of(), Map.of("peppy", PEPPY_UID), history);
        Context ctx = context("peppy", "m123456", "HD").withReplies(channel);

        handler.handleAddPp(ctx);

        assertEquals(1, requests.size());
        RecordedRequest req = requests.getFirst();
        assertEquals("/users/" + PEPPY_UID + "/addpp", req.path());
        assertEquals(123456L, req.body().get("beatmapId").getAsLong());
        assertEquals(List.of("HD"), toStringList(req.body().getAsJsonArray("conditions")));
    }

    @Test
    void trailingMentionOverridesTargetAndIsExcludedFromConditions() {
        CapturingReplyChannel channel = new CapturingReplyChannel();
        TargetHistory history = new TargetHistory();
        AddPpCommandHandler handler = createHandler(
                Map.of(SENDER_ID, SENDER_UID, MENTION_ID, MENTION_UID),
                Map.of(),
                history
        );

        handler.handleAddPp(context("m123456", "HD", MENTION_TOKEN).withReplies(channel));
        handler.handleAddPp(context("m123456", MENTION_TOKEN).withReplies(channel));

        assertEquals(2, requests.size());
        assertEquals("/users/" + MENTION_UID + "/addpp", requests.get(0).path());
        assertEquals(123456L, requests.get(0).body().get("beatmapId").getAsLong());
        assertEquals(List.of("HD"), toStringList(requests.get(0).body().getAsJsonArray("conditions")));

        assertEquals("/users/" + MENTION_UID + "/addpp", requests.get(1).path());
        assertEquals(123456L, requests.get(1).body().get("beatmapId").getAsLong());
        assertEquals(List.of(), toStringList(requests.get(1).body().getAsJsonArray("conditions")));
    }

    @Test
    void readScoreTargetParsesPlainUsernameAndScoreShortcut() {
        TargetInput target = TargetInput.readScoreTarget(new String[]{"peppy", "bp5"});

        assertEquals(TargetInput.Kind.BP, target.kind());
        assertEquals(5L, target.index());
        assertEquals("peppy", target.player());
        assertEquals(2, target.consumedArgs());
    }

    private AddPpCommandHandler createHandler(Map<String, Long> bindings, Map<String, Long> usernames, TargetHistory history) {
        Resolver resolver = new Resolver(bindings::get);
        TargetResolver targetResolver = new TargetResolver(resolver, _ -> null);
        return new AddPpCommandHandler(
                new AddPpApi(endpoint, null),
                resolver,
                targetResolver,
                history,
                player -> {
                    try {
                        long uid = Long.parseLong(player);
                        if (uid > 0) return uid;
                    } catch (NumberFormatException ignored) {
                    }
                    Long resolved = usernames.get(player);
                    if (resolved == null) {
                        throw new IllegalArgumentException("Unknown user: " + player);
                    }
                    return resolved;
                }
        );
    }

    private static Context context(String... args) {
        return new Context(
                "sender", "sender", SENDER_ID,
                "group-1", "msg-1", "addpp",
                args, String.join(" ", args), "/addpp " + String.join(" ", args),
                null, null, Context.Permission.MEMBER, Map.of()
        );
    }

    private static List<String> toStringList(JsonArray array) {
        List<String> values = new ArrayList<>();
        array.forEach(e -> values.add(e.getAsString()));
        return values;
    }

    private static AddPpApi.Result sampleResult(long uid) {
        Mod hd = new Mod();
        hd.setAcronym("HD");
        ScoreState state = new ScoreState(500, 0, 0, 0, 0, 0, 490, 8, 1, 1, null);
        DifficultyAttributes diff = new DifficultyAttributes(6.5, 1000, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0);
        ScoreAttributes attr = new ScoreAttributes(0.985, state, null, diff, null, List.of(hd));
        AddPpApi.MapResult map = new AddPpApi.MapResult(123456L, "Test Song", "Insane", attr);
        AddPpApi.RankProjection projection = new AddPpApi.RankProjection(12000L, "COVERED", "2026-12-26T00:00:00Z", false);
        return new AddPpApi.Result("tester", uid, 12500L, 5000.0, 5025.0, 25.0, 300.0, 1, 200, List.of(5), false, map, projection, true);
    }

    private record RecordedRequest(String method, String path, JsonObject body) {
    }
}
