package xyz.zcraft.seira.command.handler;

import xyz.zcraft.osu.model.User;
import xyz.zcraft.osu.model.UserExtended;
import xyz.zcraft.osu.model.multiplayer.Room;
import xyz.zcraft.seira.api.OstellaApi;
import xyz.zcraft.seira.api.RomAIApi;
import xyz.zcraft.seira.api.data.OsuToken;
import xyz.zcraft.seira.api.data.Response;
import xyz.zcraft.seira.api.data.RomAIMatch;
import xyz.zcraft.seira.bot.data.msg.PendingMessage;
import xyz.zcraft.seira.command.Context;
import xyz.zcraft.seira.command.ResolutionException;
import xyz.zcraft.seira.command.TaskCoordinator;
import xyz.zcraft.seira.command.parse.Resolver;
import xyz.zcraft.seira.db.UserDataStore;
import xyz.zcraft.seira.watch.MPVersion;
import xyz.zcraft.seira.watch.MPWatchService;
import xyz.zcraft.seira.watch.RoomWatchView;

import java.util.Locale;
import java.util.Objects;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static xyz.zcraft.seira.command.reply.ReplyFactory.ExternalUrls.PERMISSION;
import static xyz.zcraft.seira.command.reply.ReplyFactory.at;

public final class MPWatchCommandHandler {
    private static final String USAGE =
            "用法：/mpwatch [start] <房间ID> [stable|lazer]；"
                    + "/mpwatch [start] <房间链接>；/mpwatch stop [all]；/mpwatch status";
    private static final Pattern LAZER_ROOM_URL = Pattern.compile(
            "(?i)^https?://(?:www\\.)?osu\\.ppy\\.sh/multiplayer/rooms/(\\d+)(?:[/?#].*)?$"
    );
    private static final Pattern STABLE_ROOM_URL = Pattern.compile(
            "(?i)^https?://(?:www\\.)?osu\\.ppy\\.sh/(?:community/matches|mp)/(\\d+)(?:[/?#].*)?$"
    );
    private static final Pattern BO = Pattern.compile(
            "^bo(\\d+)$"
    );
    private final TaskCoordinator taskCoordinator;
    private final MPWatchService watchService;
    private final Resolver resolver;
    private final Function<String, OsuToken> tokenProvider;

    public MPWatchCommandHandler(
            TaskCoordinator taskCoordinator,
            Resolver resolver,
            MPWatchService watchService
    ) {
        this(taskCoordinator, resolver, watchService, UserDataStore::findOsuToken);
    }

    public MPWatchCommandHandler(
            TaskCoordinator taskCoordinator,
            Resolver resolver,
            MPWatchService watchService,
            Function<String, OsuToken> tokenProvider
    ) {
        this.taskCoordinator = Objects.requireNonNull(taskCoordinator);
        this.resolver = Objects.requireNonNull(resolver);
        this.watchService = Objects.requireNonNull(watchService);
        this.tokenProvider = Objects.requireNonNull(tokenProvider);
    }

    private static String formatRoom(RoomWatchView view) {
        return view.version().value() + " - " + view.roomId() + " `" + view.roomName() + "`";
    }

    private static void usage(Context ctx) {
        ctx.sendReply(PendingMessage.ofMarkdownRaw(at(ctx) + USAGE));
    }

    public void handleMpWatch(Context ctx) {
        if (!ctx.inGroup()) {
            ctx.sendReply(PendingMessage.ofMarkdownRaw(at(ctx) + "/mpwatch 仅支持群聊使用。"));
            return;
        }

        if (ctx.argumentCount() == 0) {
            handleStart(ctx, 0);
            return;
        }

        switch (ctx.argument(0).toLowerCase(Locale.ROOT)) {
            case "start" -> handleStart(ctx, 1);
            case "stop" -> handleStop(ctx);
            case "status", "list" -> handleStatus(ctx);
            default -> handleStart(ctx, 0);
        }
    }

    public void handleRomAI(Context ctx) {
        if (!ctx.inGroup()) {
            ctx.sendReply(PendingMessage.ofMarkdownRaw(at(ctx) + "/romai 仅支持群聊使用。"));
            return;
        }

        String username;
        if (ctx.argumentCount() == 0) {
            final Long boundUid = resolver.resolveBoundUid(ctx.senderUserId());
            if (boundUid == null) {
                ctx.sendReply(at(ctx) + "由于未绑定，无法查找正在进行的 RomAI 比赛喵。");
                return;
            }

            final UserExtended userRaw = OstellaApi.getUserRaw(boundUid);

            username = userRaw.getUsername();
        } else if (ctx.argumentCount() == 1) {
            final String player = resolver.player(ctx.argument(0), null);
            final User content = OstellaApi.getUserRaw(OstellaApi.resolveUid(player));
            username = content.getUsername();
        } else {
            ctx.sendReply(at(ctx) + "用法：/romai [@user]");
            return;
        }

        final RomAIMatch match = RomAIApi.getMatchFor(username);

        if (match == null) {
            ctx.sendReply(at(ctx) + username + "不在打 RomAI 喵。");
            return;
        }

        String teamString;

        if (match.teams() != null) {
            teamString = """
                    > Team A: %s
                    > Team B: %s
                    """.formatted(
                    String.join(", ", match.teams().teamA()),
                    String.join(", ", match.teams().teamB()
                    ).trim()
            );
        } else if (match.players() != null && !match.players().isEmpty()) {
            teamString = "> `%s` vs `%s`".formatted(match.players().getFirst(), match.players().getLast());
        } else {
            teamString = "";
        }

        final PendingMessage msg = PendingMessage.ofMarkdownRaw(
                at(ctx) + """
                        正在启动 RomAI 监视喵。
                        > %s - %s
                        > ELO %s · BO%s
                        %s
                        """.formatted(
                        match.lobbyId(), match.mode(),
                        (match.customELO() == null ? "?" : match.customELO().toString()),
                        (match.customBO() == null ? "7" : match.customBO().toString()),
                        teamString
                ).trim()
        );

        try (var _ = taskCoordinator.beginRequest(ctx, "Start RomAI Watch")) {
            if (!ctx.sendMessage(msg).success()) {
                ctx.sendReply(PendingMessage.ofMarkdownRaw(at(ctx) +
                        "由于缺少主动消息权限，无法启动监视！权限配置请见[这里](" + PERMISSION + ")~"
                ));
                return;
            }
            try {
                RoomWatchView view = watchService.watch(
                        ctx.groupId(),
                        ctx.senderUserId(),
                        MPVersion.STABLE,
                        Long.parseLong(match.lobbyId()),
                        (match.customBO() == null ? 7 : match.customBO()),
                        0
                );
                ctx.sendReply(PendingMessage.ofMarkdownRaw(
                        at(ctx) + "已开始监视" + formatRoom(view) + "喵。"
                ));
            } catch (IllegalArgumentException | IllegalStateException e) {
                throw new ResolutionException(e.getMessage());
            }
        }
    }

    private void handleStart(Context ctx, int argumentOffset) {
        int startArgumentCount = ctx.argumentCount() - argumentOffset;
        if (startArgumentCount < 0 || startArgumentCount > 4) {
            usage(ctx);
            return;
        }

        RoomTarget target;
        if (startArgumentCount == 0) {
            final OsuToken osuToken = tokenProvider.apply(ctx.senderUserId());
            if (osuToken == null) {
                ctx.sendReply(PendingMessage.ofMarkdownRaw(at(ctx) + "由于未绑定账户或授权已失效，无法获取当前房间，请手动提供ID或重新绑定~"));
                return;
            }
            final Response<Room> Room = OstellaApi.getMultiplayerRoom(osuToken.accessToken());
            target = new RoomTarget(Room.getContent().getId(), MPVersion.LAZER, null, null);
        } else {
            MPVersion version = null;
            Integer customBo = null;
            Integer customWarmups = null;
            long roomId;

            int index = argumentOffset;

            final Matcher lazerMatcher = LAZER_ROOM_URL.matcher(ctx.argument(index));
            final Matcher stableMatcher = STABLE_ROOM_URL.matcher(ctx.argument(index));

            try {
                if (lazerMatcher.matches()) {
                    roomId = Long.parseLong(lazerMatcher.group(1));
                    version = MPVersion.LAZER;
                    index++;
                } else if (stableMatcher.matches()) {
                    roomId = Long.parseLong(stableMatcher.group(1));
                    version = MPVersion.STABLE;
                    index++;
                } else if (ctx.argument(index).matches("\\d+")) {
                    roomId = Long.parseLong(ctx.argument(index++));
                    if (ctx.argumentCount() > index) {
                        String arg = ctx.argument(index);
                        if ("stable".equalsIgnoreCase(arg) || "stb".equalsIgnoreCase(arg)) {
                            version = MPVersion.STABLE;
                            index++;
                        } else if ("lazer".equalsIgnoreCase(arg) || "lzr".equalsIgnoreCase(arg)) {
                            version = MPVersion.LAZER;
                            index++;
                        }
                    }
                } else {
                    ctx.sendReply("请指定监视目标喵。");
                    return;
                }

                for (int i = index; i < ctx.argumentCount(); i++) {
                    final String arg = ctx.argument(i);
                    final Matcher boMatcher = BO.matcher(arg);

                    if (boMatcher.matches()) {
                        customBo = Integer.valueOf(boMatcher.group(1));
                    } else if (arg.matches("\\d+")) {
                        customWarmups = Integer.parseInt(arg);
                    } else {
                        ctx.sendReply(PendingMessage.ofMarkdownRaw(at(ctx) + "未知的参数: " + arg));
                        return;
                    }
                }
            } catch (NumberFormatException _) {
                ctx.sendReply(PendingMessage.ofMarkdownRaw(at(ctx) + "数字参数超出范围或无效。"));
                return;
            }

            target = new RoomTarget(roomId, version, customBo, customWarmups);
        }

        try (var _ = taskCoordinator.beginRequest(ctx, "Start Multiplayer Room Watch")) {
            if (!ctx.sendMessage(PendingMessage.ofString("正在尝试启动多人房间监视……")).success()) {
                ctx.sendReply(PendingMessage.ofMarkdownRaw(at(ctx) +
                        "由于缺少主动消息权限，无法启动监视！权限配置请见[这里](" + PERMISSION + ")~"
                ));
                return;
            }
            try {
                RoomWatchView view = watchService.watch(
                        ctx.groupId(), ctx.senderUserId(), target.version(), target.roomId(), target.customBo(), target.customWarmUps()
                );
                ctx.sendReply(PendingMessage.ofMarkdownRaw(
                        at(ctx) + "已开始监视" + formatRoom(view) + "喵。"
                ));
            } catch (IllegalArgumentException | IllegalStateException e) {
                throw new ResolutionException(e.getMessage());
            }
        }
    }

    private void handleStop(Context ctx) {
        if (ctx.argumentCount() == 2 && "all".equalsIgnoreCase(ctx.argument(1))) {
            int stoppedCount = watchService.stopAll(ctx.groupId()).size();
            ctx.sendReply(PendingMessage.ofMarkdownRaw(at(ctx) + (stoppedCount == 0
                    ? "当前群聊没有多人房间监视。"
                    : "已停止当前群聊的全部 " + stoppedCount + " 个多人房间监视。")));
            return;
        }
        if (ctx.argumentCount() != 1) {
            usage(ctx);
            return;
        }
        RoomWatchView stopped = watchService.stop(ctx.groupId(), ctx.senderUserId());
        ctx.sendReply(PendingMessage.ofMarkdownRaw(at(ctx) + (stopped == null
                ? "你当前没有在本群启动多人房间监视。"
                : "已停止你启动的监视：" + formatRoom(stopped) + "。")));
    }

    private void handleStatus(Context ctx) {
        if (ctx.argumentCount() != 1) {
            usage(ctx);
            return;
        }
        RoomWatchView view = watchService.get(ctx.groupId(), ctx.senderUserId());
        ctx.sendReply(PendingMessage.ofMarkdownRaw(at(ctx) + (view == null
                ? "你当前没有在本群启动多人房间监视。"
                : "你当前正在监视" + formatRoom(view) + "。")));
    }

    record RoomTarget(long roomId, MPVersion version, Integer customBo, Integer customWarmUps) {
    }
}
