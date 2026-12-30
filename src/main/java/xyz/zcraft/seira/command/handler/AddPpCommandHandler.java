package xyz.zcraft.seira.command.handler;

import xyz.zcraft.osu.model.ModSettings;
import xyz.zcraft.osu.parser.data.beatmap.DifficultyAttributes;
import xyz.zcraft.seira.addpp.AddPpApi;
import xyz.zcraft.seira.addpp.AddPpQuery;
import xyz.zcraft.seira.api.OstellaApi;
import xyz.zcraft.seira.command.Context;
import xyz.zcraft.seira.command.ResolutionException;
import xyz.zcraft.seira.command.TargetHistory;
import xyz.zcraft.seira.command.parse.Resolver;
import xyz.zcraft.seira.command.parse.TargetInput;
import xyz.zcraft.seira.command.parse.TargetResolver;
import xyz.zcraft.seira.command.reply.CommandUsage;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.function.ToLongFunction;
import java.util.regex.Pattern;

import static xyz.zcraft.seira.command.reply.ReplyFactory.at;

public final class AddPpCommandHandler {
    private static final Pattern PP = Pattern.compile("([0-9]+(?:\\.[0-9]+)?)(?:pp)?(?:\\s*[*×]\\s*(\\d+))?", Pattern.CASE_INSENSITIVE);
    private static final String MAP_TARGET = "(?i)(m\\d+|(?:rs|rp|bp|bd|p|b)\\d*)";
    private final AddPpApi api;
    private final Resolver resolver;
    private final TargetHistory history;
    private final TargetResolver targetResolver;
    private final ToLongFunction<String> uidResolver;

    public AddPpCommandHandler(AddPpApi api, Resolver resolver, TargetResolver targetResolver, TargetHistory history) {
        this(api, resolver, targetResolver, history, OstellaApi::resolveUid);
    }

    AddPpCommandHandler(AddPpApi api, Resolver resolver, TargetResolver targetResolver, TargetHistory history,
                        ToLongFunction<String> uidResolver) {
        this.api = api;
        this.resolver = resolver;
        this.targetResolver = targetResolver;
        this.history = history;
        this.uidResolver = uidResolver;
    }

    public static String format(AddPpApi.Result result) {
        StringBuilder text = new StringBuilder();
        text.append(String.format(Locale.ROOT, "玩家 `%s` 如果新增成绩：%.2fpp × %d", result.username(), result.scorePp(), result.count()));
        if (result.map() != null) {
            var map = result.map();
            var attr = map.attr();
            var state = attr.state();
            text.append("\n> ").append(escape(map.title())).append("\n> [").append(escape(map.difficulty())).append("]");
            final DifficultyAttributes diff = attr.difficulty();
            text.append(String.format(Locale.ROOT, "\n> +%s · %.2f★ \n> %.4f%% · %dx/%dx\n300/100/50/Miss：%d/%d/%d/%d",
                    attr.mods().isEmpty() ? "NM" : ModSettings.format(attr.mods()),
                    diff.starRating(), attr.accuracy() * 100, state.maxCombo(), diff.maxCombo(),
                    state.n300(), state.n100(), state.n50(), state.misses()));
            if (result.replaced())
                text.append("\n> (替换同图已有BP)");
        } else {
            text.append("\n> (视为不同谱面的新成绩)");
        }

        text.append(String.format(Locale.ROOT, "\n\n总 PP：%.2f → __%.2f__ (+%.2f)", result.beforePp(), result.afterPp(), result.change()));
        if (result.change() < 1e-9) {
            text.append("\n全球排名：").append(rank(result.rank())).append(" → __").append(rank(result.rank())).append("__ (+0)");
        } else {
            var projection = result.rankProjection();
            text.append("\n全球排名：").append(rank(result.rank())).append(" → ");
            if ("COVERED".equals(projection.status())) {
                long next = projection.rank();
                text.append("__#").append(next).append("__");
                if (result.rank() != null && result.rank() > 0)
                    text.append(" (+").append(result.rank() - next).append(")");
            } else if ("HIGH_PP".equals(projection.status())) {
                text.append(projection.rank() == 1 ? "~#1" : "<#" + projection.rank());
            } else text.append(">#").append(projection.rank());
        }
        if (result.positions() != null && !result.positions().isEmpty()) {
            int first = result.positions().getFirst(), last = result.positions().getLast();
            if (first <= 200)
                text.append("\n成绩位置：BP #").append(first).append(first == last ? "" : "–#" + last);
            else text.append("\n成绩未进入前 200 BP喵");
        }

        if (!result.ranked()) {
            text.append("\n> ...但是本成绩不能计入排名喵。");
        }

        return text.toString();
    }

    private static String rank(Long rank) {
        return rank == null || rank <= 0 ? "暂无排名" : "#" + rank;
    }

    private static String escape(String text) {
        return text == null ? "" : text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("[", "\\[").replace("]", "\\]").replace("*", "\\*").replace("_", "\\_");
    }

    public void handleAddPp(Context ctx) {
        try {
            String[] args = ctx.args();
            if (args.length > 0 && (args[0].matches(MAP_TARGET)
                    || (args.length > 1 && args[1].matches(MAP_TARGET)))) {
                handleMapPp(ctx);
            } else {
                handleRawPp(ctx);
            }
        } catch (IllegalArgumentException | ResolutionException e) {
            ctx.sendReply(at(ctx) + e.getMessage() + "\n> " + CommandUsage.ADDPP);
        }
    }

    private void handleRawPp(Context ctx) {
        String[] args = ctx.args();
        if (args.length == 0) throw new IllegalArgumentException("请提供单条成绩的 PP 喵。");
        var matcher = PP.matcher(String.join(" ", args));
        boolean hasPlayer = args.length > 1 && !matcher.matches();
        String player = hasPlayer ? args[0] : null;
        if (player != null && (player.isBlank() || player.equals("@")))
            throw new IllegalArgumentException("请提供有效的目标玩家喵。");
        if (hasPlayer) matcher = PP.matcher(String.join(" ", Arrays.copyOfRange(args, 1, args.length)));
        if (!matcher.matches())
            throw new IllegalArgumentException("无法解析 PP 参数。请使用 123 或 200*4 喵。");
        double pp;
        int count;
        try {
            pp = Double.parseDouble(matcher.group(1));
            count = matcher.group(2) == null ? 1 : Integer.parseInt(matcher.group(2));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("PP 或条数过大喵。");
        }
        if (!Double.isFinite(pp) || pp <= 0 || pp > 100_000_000 || count < 1 || count > 200)
            throw new IllegalArgumentException("单条 PP 必须为 0–100000000 之间的正数，条数为 1–200喵。");
        var query = new AddPpQuery(pp, count, null, List.of());
        Long uid = resolveTargetUid(ctx, player);
        if (uid == null || uid <= 0) {
            ctx.sendReply(at(ctx) + CommandUsage.NO_BIND);
            return;
        }
        var result = api.estimate(uid, query);
        ctx.sendReply(at(ctx) + (player == null ? "" : "目标玩家：" + uid + "\n") + format(result));
    }

    private Long resolveTargetUid(Context ctx, String player) {
        if (player == null) {
            return resolver.resolveBoundUid(ctx.senderUserId());
        }
        return uidResolver.applyAsLong(resolver.player(player, ctx.senderUserId()));
    }

    private void handleMapPp(Context ctx) {
        String[] args = ctx.args();

        String[] targetArgs = args[0].matches(MAP_TARGET)
                ? new String[]{args[0]}
                : new String[]{args[0], args[1]};
        TargetInput target = TargetInput.readScoreTarget(targetArgs);

        int conditionStart = target.consumedArgs();
        int conditionEnd = args.length;
        String targetPlayer = target.player();
        if (conditionStart < args.length && resolver.looksLikeMention(args[args.length - 1])) {
            conditionEnd = args.length - 1;
            targetPlayer = args[args.length - 1];
        }

        Long uid = resolveTargetUid(ctx, targetPlayer);
        if (uid == null || uid <= 0) {
            ctx.sendReply(at(ctx) + CommandUsage.NO_BIND);
            return;
        }

        final TargetHistory.Ids ids = targetResolver.beatmap(ctx, target, history.get(ctx));
        final Long beatmapId = ids.beatmapId();
        if (beatmapId == null || beatmapId <= 0) throw new IllegalArgumentException("未找到谱面喵。");

        history.remember(ctx, ids);

        var query = new AddPpQuery(null, 1, beatmapId, List.of(args).subList(conditionStart, conditionEnd));
        var result = api.estimate(uid, query);

        ctx.sendReply(at(ctx) + format(result));
    }
}
