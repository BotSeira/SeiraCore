package xyz.zcraft.seira.command.handler;

import org.apache.logging.log4j.Logger;
import xyz.zcraft.osu.model.UserExtended;
import xyz.zcraft.seira.api.ApiRequestException;
import xyz.zcraft.seira.api.OstellaApi;
import xyz.zcraft.seira.api.data.MissData;
import xyz.zcraft.seira.api.data.Response;
import xyz.zcraft.seira.bot.data.msg.PendingMessage;
import xyz.zcraft.seira.challenge.ChallengeService;
import xyz.zcraft.seira.command.Context;
import xyz.zcraft.seira.command.ResolutionException;
import xyz.zcraft.seira.command.TargetHistory;
import xyz.zcraft.seira.command.TaskCoordinator;
import xyz.zcraft.seira.command.parse.*;
import xyz.zcraft.seira.command.reply.CommandUsage;
import xyz.zcraft.seira.command.reply.ReplyFactory;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static xyz.zcraft.seira.command.reply.ReplyFactory.at;

public final class ScoreCommandHandler {
    private static final int MAX_SCORE_LIST_COUNT = 200;
    private static final Pattern SCORE_LIST_RANGE_PATTERN = Pattern.compile("^(\\d+)(?:-(\\d+))?$");
    private static final Logger LOG = org.apache.logging.log4j.LogManager.getLogger(ScoreCommandHandler.class);
    final AtomicInteger reworkBestWaiting = new AtomicInteger(0);
    private final Resolver resolver;
    private final TargetResolver targets;
    private final TargetHistory history;
    private final TaskCoordinator taskCoordinator;
    private final ReplyFactory replyFactory;
    private final ChallengeService challengeService;

    public ScoreCommandHandler(
            Resolver resolver,
            TargetResolver targets,
            TargetHistory history,
            TaskCoordinator taskCoordinator,
            ReplyFactory replyFactory,
            ChallengeService challengeService
    ) {
        this.challengeService = challengeService;
        this.resolver = resolver;
        this.targets = targets;
        this.history = history;
        this.taskCoordinator = taskCoordinator;
        this.replyFactory = replyFactory;
    }

    static TbArguments parseTbArguments(String[] args) {
        int days = 1;
        int targetIndex = 0;
        if (args.length > 0 && args[0].startsWith("#")) {
            try {
                days = Integer.parseInt(args[0].substring(1));
            } catch (NumberFormatException e) {
                return null;
            }
            if (days <= 0) return null;
            targetIndex = 1;
        }
        if (args.length - targetIndex > 1) return null;
        return new TbArguments(days, args.length > targetIndex ? args[targetIndex] : null);
    }

    static ScoreListRange parseScoreListRange(String value) {
        Matcher matcher = SCORE_LIST_RANGE_PATTERN.matcher(value);
        if (!matcher.matches()) return null;
        try {
            int first = Integer.parseInt(matcher.group(1));
            String endGroup = matcher.group(2);
            int start = endGroup == null ? 1 : first;
            int end = endGroup == null ? first : Integer.parseInt(endGroup);
            if (start <= 0 || start > end || end > MAX_SCORE_LIST_COUNT) return null;
            return new ScoreListRange(start, end);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    public static long parseScoreId(String id) {
        if (id.startsWith("loc")) {
            id = "-" + id.substring(3);
        }
        return Long.parseLong(id);
    }

    public static String formatScoreId(long id) {
        if (id == Long.MIN_VALUE || id == 0) {
            throw new IllegalArgumentException("Invalid score ID: " + id);
        }
        return id < 0 ? "loc" + -id : String.valueOf(id);
    }

    @Deprecated
    void collectChallengeScores(Context ctx, Response<?> response) {
        if (!ctx.inGroup()) return;
        var ids = new java.util.LinkedHashSet<Long>();
        var values = new java.util.ArrayList<String>();
        if (response.getScoreId() != null) values.add(response.getScoreId());
        if (response.getScoreIds() != null) values.addAll(response.getScoreIds());
        for (String value : values) {
            try {
                ids.add(Long.parseLong(value.trim()));
            } catch (NumberFormatException ignored) {
                // Ignore malformed optional response metadata.
            }
        }
        try {
            challengeService.acceptQueriedScores(ctx.groupId(), ids);
        } catch (RuntimeException e) {
            LOG.warn("Failed to update group challenge from score query", e);
        }
    }

    public void handleBests(Context ctx) {
        if (ctx.args().length == 0) {
            String player = resolver.player(null, ctx.senderUserId());
            try (var _ = taskCoordinator.beginRequest(ctx, "Score")) {
                long uid = OstellaApi.resolveUid(player);
                String scoreId = OstellaApi.lookupPlayerScore(uid, "bp", 1, List.of(), null);
                var response = OstellaApi.getScoreResponse(scoreId);
//                collectChallengeScores(ctx, response);
                history.remember(ctx, null, null, scoreId);
                ctx.sendReply(taskCoordinator.imageMessage(response, replyFactory.scoreMessage(ctx, response)));
            }
            return;
        }

        if (resolver.looksLikeMention(ctx.args()[0])) {
            if (ctx.args().length == 1 || (ctx.args().length > 1 && ScoreFilterArguments.looksLikeFilter(ctx.args()[1]))) {
                handleFilteredSingleScore(ctx, "bp");
                return;
            }
        } else if (ScoreFilterArguments.looksLikeFilter(ctx.args()[0])) {
            handleFilteredSingleScore(ctx, "bp");
            return;
        }

        var request = parseScoreListRequest(ctx, CommandUsage.BP);
        if (request == null) return;
        var range = request.range();
        var player = request.player();
        var filters = request.filters();
        try (var _ = taskCoordinator.beginRequest(ctx, "Best Scores")) {
            long uid = OstellaApi.resolveUid(player);
            var response = OstellaApi.getBoNResponse(
                    range.end(),
                    range.start(),
                    uid,
                    filters.filters()
            );
//            collectChallengeScores(ctx, response);
            ctx.sendReply(PendingMessage.ofImageBase64(response.getContent().toBase64()));
//            ctx.sendReply(taskCoordinator.imageMessage(response, replyFactory.bpMessage(ctx, response)));
        }
    }

    public void handleDerankedBests(Context ctx) {
        if (ctx.args().length == 0) {
            String player = resolver.player(null, ctx.senderUserId());
            try (var _ = taskCoordinator.beginRequest(ctx, "Score")) {
                long uid = OstellaApi.resolveUid(player);
                String scoreId = OstellaApi.lookupPlayerScore(uid, "bd", 1, List.of(), null);
                var response = OstellaApi.getScoreResponse(scoreId);
//                collectChallengeScores(ctx, response);
                history.remember(ctx, null, null, scoreId);
                ctx.sendReply(taskCoordinator.imageMessage(response, replyFactory.scoreMessage(ctx, response)));
            }
            return;
        }

        if (resolver.looksLikeMention(ctx.args()[0])) {
            if (ctx.args().length == 1 || (ctx.args().length > 1 && ScoreFilterArguments.looksLikeFilter(ctx.args()[1]))) {
                handleFilteredSingleScore(ctx, "bd");
                return;
            }
        } else if (ScoreFilterArguments.looksLikeFilter(ctx.args()[0])) {
            handleFilteredSingleScore(ctx, "bd");
            return;
        }

        var request = parseScoreListRequest(ctx, CommandUsage.BD);
        if (request == null) return;
        var range = request.range();
        var player = request.player();
        try (var _ = taskCoordinator.beginRequest(ctx, "Deranked Best")) {
            long uid = OstellaApi.resolveUid(player);
            var response = OstellaApi.getBestDerankedResponse(
                    range.end(),
                    range.start(),
                    uid
            );

            ctx.sendReply(PendingMessage.ofImageBase64(response.getContent().toBase64()));
//            ctx.sendReply(taskCoordinator.imageMessage(response, replyFactory.bpMessage(ctx, response)));
        }
    }

    public void handlePpCalculators(Context ctx) {
        var calculators = OstellaApi.getPpCalculators();
        if (calculators.isEmpty()) {
            ctx.sendReply("当前没有可用的 PP 计算器喵");
            return;
        }
        var table = new StringBuilder(at(ctx) + "当前可用的计算器版本：\n");
        table.append("| ID | 名称 | 描述 | 日期 | 提交 |\n");
        table.append("|----|----|----|----|----|\n");
        for (var p : calculators) {
            table.append("| #%d | %s | %s | %s | %s |\n".formatted(
                    p.id(), p.name(), p.description(), p.date(), p.commit()));
        }
        ctx.sendReply(table.toString().trim());
    }

    public void handleReworkedBests(Context ctx) {
        String selector = PpVersion.trailingSelector(ctx.args());
        int count = ctx.argumentCount() - (selector == null ? 0 : 1);
        if (count > 1) {
            ctx.sendReply(at(ctx) + "用法：/rework [目标] [版本] \n> 可用 /ppcalc 查询版本喵。");
            return;
        }
        String player = resolver.player(count == 0 ? null : ctx.argument(0), ctx.senderUserId());
        var version = PpVersion.resolve(selector, OstellaApi.getPpCalculators());
        try (var _ = taskCoordinator.beginRequest(ctx, "Deranked Best")) {
            final int i = reworkBestWaiting.incrementAndGet();
            long uid = OstellaApi.resolveUid(player);
            final UserExtended userRaw = OstellaApi.getUserRaw(uid);
            ctx.sendReply(at(ctx) + "正在计算玩家 `%s` 在 `%s` 下的 BP，请稍作等待喵。\n> 目前你在计算队列的第 `%d` 位~"
                    .formatted(userRaw.getUsername(), version.label(), i));
            var response = OstellaApi.getReworkedBestResponse(uid, version.target(), version.base());

            ctx.sendReply(PendingMessage.ofImageBase64(response.getContent().toBase64()));
        } finally {
            reworkBestWaiting.decrementAndGet();
        }
    }

    public void handleRandomBest(Context ctx) {
        if (ctx.argumentCount() > 1) {
            ctx.sendReply(at(ctx) + "用法：/rbp [目标]");
            return;
        }

        String player = resolver.player(ctx.argumentCount() == 1 ? ctx.argument(0) : null, ctx.senderUserId());

        try (var _ = taskCoordinator.beginRequest(ctx, "Score")) {
            long uid = OstellaApi.resolveUid(player);
            String scoreId = OstellaApi.lookupPlayerScore(uid, "bp", ThreadLocalRandom.current().nextInt(200) + 1, List.of(), null);
            var response = OstellaApi.getScoreResponse(scoreId);
//            collectChallengeScores(ctx, response);
            history.remember(ctx, null, null, scoreId);
            ctx.sendReply(taskCoordinator.imageMessage(response, replyFactory.scoreMessage(ctx, response)));
        }
    }

    public void handleRecentScores(Context ctx, boolean includeFail) {
        String macroType;
        if (ctx.command().equals("ps")) {
            macroType = "rp";
        } else {
            macroType = ctx.command();
        }
        if (ctx.args().length == 0) {
            String player = resolver.player(null, ctx.senderUserId());
            try (var _ = taskCoordinator.beginRequest(ctx, "Score")) {
                long uid = OstellaApi.resolveUid(player);
                String scoreId = OstellaApi.lookupPlayerScore(uid, macroType, 1, List.of(), null);
                var response = OstellaApi.getScoreResponse(scoreId);
//                collectChallengeScores(ctx, response);
                history.remember(ctx, null, null, scoreId);
                ctx.sendReply(taskCoordinator.imageMessage(response, replyFactory.scoreMessage(ctx, response)));
            }
            return;
        }

        if (resolver.looksLikeMention(ctx.args()[0])) {
            if (ctx.args().length == 1 || (ctx.args().length > 1 && ScoreFilterArguments.looksLikeFilter(ctx.args()[1]))) {
                handleFilteredSingleScore(ctx, macroType);
                return;
            }
        } else if (ScoreFilterArguments.looksLikeFilter(ctx.args()[0])) {
            handleFilteredSingleScore(ctx, macroType);
            return;
        }

        var request = parseScoreListRequest(ctx, CommandUsage.RS);
        if (request == null) return;
        var range = request.range();
        var player = request.player();
        var filters = request.filters();
        try (var _ = taskCoordinator.beginRequest(ctx, "Recent Score")) {
            long uid = OstellaApi.resolveUid(player);
            var response = OstellaApi.getRecentResponse(
                    range.end(),
                    range.start(),
                    uid,
                    includeFail,
                    filters.filters()
            );
//            collectChallengeScores(ctx, response);
            ctx.sendReply(PendingMessage.ofImageBase64(response.getContent().toBase64()));
//            ctx.sendReply(taskCoordinator.imageMessage(response, replyFactory.rsMessage(ctx, response)));
        }
    }

    public void handleTodayBest(Context ctx) {
        TbArguments request = parseTbArguments(ctx.args());
        if (request == null) {
            ctx.sendReply(PendingMessage.ofMarkdownRaw(at(ctx) + CommandUsage.TB));
            return;
        }

        String player = resolver.player(request.target(), ctx.senderUserId());
        try (var _ = taskCoordinator.beginRequest(ctx, "Recent Best Scores")) {
            long uid = OstellaApi.resolveUid(player);
            var response = OstellaApi.getTodayBestResponse(uid, request.days());
//            collectChallengeScores(ctx, response);
//            ctx.sendReply(taskCoordinator.imageMessage(response, replyFactory.tbMessage(ctx, response)));
            ctx.sendReply(PendingMessage.ofImageBase64(response.getContent().toBase64()));
        }
    }

    private void handleFilteredSingleScore(Context ctx, String macroType) {
        String targetUser = null;
        int startIndex = 0;

        if (resolver.looksLikeMention(ctx.args()[0]) || resolver.looksLikeUid(ctx.args()[0])) {
            targetUser = resolver.player(ctx.args()[0], ctx.senderUserId());
            startIndex = 1;
        }

        ScoreFilterArguments.ParseResult filters = ScoreFilterArguments.parse(ctx.args(), startIndex);
        if (filters.isError()) {
            ctx.sendReply(PendingMessage.ofMarkdownRaw(at(ctx) + filters.errorMessage() + "\n" + CommandUsage.SCORE_FILTERS));
            return;
        }

        if (targetUser == null) targetUser = resolver.player(null, ctx.senderUserId());

        try (var _ = taskCoordinator.beginRequest(ctx, "Score")) {
            long uid = OstellaApi.resolveUid(targetUser);
            String scoreId = OstellaApi.lookupPlayerScore(uid, macroType, 1, filters.filters(), null);
            var response = OstellaApi.getScoreResponse(scoreId);
//            collectChallengeScores(ctx, response);
            history.remember(ctx, null, null, scoreId);
            ctx.sendReply(taskCoordinator.imageMessage(response, replyFactory.scoreMessage(ctx, response)));
        }
    }

    public void handleSingleScore(Context ctx) {
        String usage = CommandUsage.S;
        TargetInput target;
        String userOverride = null;
        int optionIndex;
        boolean playerOnly = ctx.argumentCount() > 0 && resolver.looksLikeMention(ctx.argument(0))
                && (ctx.argumentCount() == 1 || ctx.argument(1).startsWith("+"));
        if (playerOnly || ctx.argumentCount() == 0 || ctx.argument(0).startsWith("+")) {
            target = TargetInput.memory();
        } else {
            target = TargetInput.readScoreTarget(ctx.args());
        }
        optionIndex = target.consumedArgs();
        if (optionIndex < ctx.argumentCount() && !ctx.argument(optionIndex).startsWith("+")) {
            userOverride = resolver.player(ctx.argument(optionIndex), ctx.senderUserId());
            optionIndex++;
        }
        var remembered = history.get(ctx);
        if ((target.kind() == TargetInput.Kind.MEMORY && remembered == null)
                || ctx.argumentCount() - optionIndex > 1
                || (optionIndex < ctx.argumentCount() && !ctx.argument(optionIndex).startsWith("+"))) {
            ctx.sendReply(PendingMessage.ofMarkdownRaw(at(ctx) + usage));
            return;
        }
        String option = optionIndex < ctx.argumentCount() ? ctx.argument(optionIndex) : null;
        String mod = option == null ? null : option.substring(1);
        List<String> filters = List.of();
        if (mod != null) {
            var parsed = ScoreFilterArguments.parse(new String[]{"mod~" + mod}, 0);
            if (parsed.isError()) {
                ctx.sendReply(PendingMessage.ofMarkdownRaw(at(ctx) + parsed.errorMessage()));
                return;
            }
            filters = parsed.filters();
        }

        try (var _ = taskCoordinator.beginRequest(ctx, "Score")) {
            var ids = targets.score(ctx, target, remembered, userOverride, filters, mod);
            var response = OstellaApi.getScoreResponse(ids.scoreId());
//            collectChallengeScores(ctx, response);
            history.remember(ctx, ids);
            ctx.sendReply(taskCoordinator.imageMessage(response, replyFactory.scoreMessage(ctx, response)));
        } catch (ApiRequestException ex) {
            if (target.kind() == TargetInput.Kind.ID && target.id().length() < 10) {
                ctx.sendReply(at(ctx) + "成绩查询失败，请稍后重试喵。\n> Tip: 若要查找指定谱面上的成绩，请使用 /sm");
            } else {
                throw ex;
            }
        }
    }

    public void handleSingleReworkedScore(Context ctx) {
        String usage = CommandUsage.RES;
        String[] args = ctx.args();
        String selector = PpVersion.trailingSelector(args);
        if (selector != null) args = Arrays.copyOf(args, args.length - 1);
        TargetInput target;
        String userOverride = null;
        int optionIndex;
        boolean playerOnly = args.length > 0 && resolver.looksLikeMention(args[0])
                && (args.length == 1 || args[1].startsWith("+"));
        if (playerOnly || args.length == 0 || args[0].startsWith("+")) {
            target = TargetInput.memory();
        } else {
            target = TargetInput.readScoreTarget(args);
        }
        optionIndex = target.consumedArgs();
        if (optionIndex < args.length && !args[optionIndex].startsWith("+")) {
            userOverride = resolver.player(args[optionIndex], ctx.senderUserId());
            optionIndex++;
        }
        var remembered = history.get(ctx);
        if ((target.kind() == TargetInput.Kind.MEMORY && remembered == null)
                || args.length - optionIndex > 1
                || (optionIndex < args.length && !args[optionIndex].startsWith("+"))) {
            ctx.sendReply(PendingMessage.ofMarkdownRaw(at(ctx) + usage));
            return;
        }
        String option = optionIndex < args.length ? args[optionIndex] : null;
        String mod = option == null ? null : option.substring(1);
        List<String> filters = List.of();
        if (mod != null) {
            var parsed = ScoreFilterArguments.parse(new String[]{"mod~" + mod}, 0);
            if (parsed.isError()) {
                ctx.sendReply(PendingMessage.ofMarkdownRaw(at(ctx) + parsed.errorMessage()));
                return;
            }
            filters = parsed.filters();
        }

        var version = PpVersion.resolve(selector, OstellaApi.getPpCalculators());

        try (var _ = taskCoordinator.beginRequest(ctx, "Score")) {
            var ids = targets.score(ctx, target, remembered, userOverride, filters, mod);
            var response = OstellaApi.getReworkedScoreResponse(ids.scoreId(), version.target(), version.base());
            history.remember(ctx, ids);
            ctx.sendReply(PendingMessage.ofImageBase64(response.getContent().toBase64()));
        } catch (ApiRequestException ex) {
            if (target.kind() == TargetInput.Kind.ID && target.id().length() < 10) {
                ctx.sendReply(at(ctx) + "成绩查询失败，请稍后重试喵。\n> Tip: 若要查找指定谱面上的成绩，请使用 /sm");
            } else {
                throw ex;
            }
        }
    }

    public void handleBeatmapScore(Context ctx) {
        String usage = CommandUsage.SM;
        TargetInput target;
        String userOverride = null;
        int optionIndex;
        boolean playerOnly = ctx.argumentCount() > 0 && resolver.looksLikeMention(ctx.argument(0))
                && (ctx.argumentCount() == 1 || ctx.argument(1).startsWith("+"));
        if (playerOnly || ctx.argumentCount() == 0 || ctx.argument(0).startsWith("+")) {
            target = TargetInput.memory();
        } else {
            target = TargetInput.read(ctx.args());
        }
        optionIndex = target.consumedArgs();
        if (optionIndex < ctx.argumentCount() && !ctx.argument(optionIndex).startsWith("+")) {
            userOverride = resolver.player(ctx.argument(optionIndex), ctx.senderUserId());
            optionIndex++;
        }
        var remembered = history.get(ctx);
        if ((target.kind() == TargetInput.Kind.MEMORY && remembered == null)
                || ctx.argumentCount() - optionIndex > 1
                || (optionIndex < ctx.argumentCount() && !ctx.argument(optionIndex).startsWith("+"))) {
            ctx.sendReply(PendingMessage.ofMarkdownRaw(at(ctx) + usage));
            return;
        }
        String option = optionIndex < ctx.argumentCount() ? ctx.argument(optionIndex) : null;
        String mod = option == null ? null : option.substring(1);
        List<String> filters = List.of();
        if (mod != null) {
            var parsed = ScoreFilterArguments.parse(new String[]{"mod~" + mod}, 0);
            if (parsed.isError()) {
                ctx.sendReply(PendingMessage.ofMarkdownRaw(at(ctx) + parsed.errorMessage()));
                return;
            }
            filters = parsed.filters();
        }
        try (var _ = taskCoordinator.beginRequest(ctx, "Score")) {
            var ids = targets.beatmap(ctx, target, remembered);
            Long beatmapId = ids.beatmapId();
            Long beatmapsetId = ids.beatmapsetId();
            String player = userOverride == null ? resolver.player(null, ctx.senderUserId()) : userOverride;
            long uid = OstellaApi.resolveUid(player);
            String scoreId = OstellaApi.lookupBeatmapScore(beatmapId, uid, filters, mod);
            var response = OstellaApi.getScoreResponse(scoreId);
//            collectChallengeScores(ctx, response);
            history.remember(ctx, beatmapsetId, beatmapId, scoreId);
            ctx.sendReply(taskCoordinator.imageMessage(response, replyFactory.scoreMessage(ctx, response)));
        }
    }

    public void handleScoreAnalysis(Context ctx) {
        var target = ctx.argumentCount() == 0
                ? TargetInput.memory() : TargetInput.readScoreTarget(ctx.args());
        var remembered = history.get(ctx);
        if ((target.kind() == TargetInput.Kind.MEMORY && remembered == null)
                || ctx.argumentCount() - target.consumedArgs() > 0) {
            ctx.sendReply(PendingMessage.ofMarkdownRaw(at(ctx) + CommandUsage.SA));
            return;
        }
        try (var _ = taskCoordinator.beginRequest(ctx, "Score Analysis")) {
            var ids = targets.score(ctx, target, remembered);
            var response = OstellaApi.getScoreAnalyzeResponse(ids.scoreId());
//            collectChallengeScores(ctx, response);
            history.remember(ctx, ids);
            ctx.sendReply(taskCoordinator.imageMessage(response, replyFactory.scoreAnalyzeMessage(ctx, response)));
        }
    }

    public void handleMissAnalysis(Context ctx) {
        var target = ctx.argumentCount() == 0 || ctx.argument(0).startsWith("#")
                ? TargetInput.memory() : TargetInput.readScoreTarget(ctx.args());
        var remembered = history.get(ctx);
        if ((target.kind() == TargetInput.Kind.MEMORY && remembered == null)
                || ctx.argumentCount() - target.consumedArgs() > 1) {
            ctx.sendReply(PendingMessage.ofMarkdownRaw(at(ctx) + CommandUsage.MA));
            return;
        }
        String indexArgument = (ctx.argumentCount() > target.consumedArgs() ? ctx.argument(target.consumedArgs()) : null);
        Integer index = indexArgument == null ? null : parseMissIndex(indexArgument, target.kind() == TargetInput.Kind.MEMORY);
        if (indexArgument != null && index == null) {
            ctx.sendReply(PendingMessage.ofMarkdownRaw(at(ctx) + CommandUsage.MA));
            return;
        }
        try (var _ = taskCoordinator.beginRequest(ctx, "Score Misses")) {
            var ids = targets.score(ctx, target, remembered);
            var response = OstellaApi.getScoreMissesResponse(ids.scoreId());
//            collectChallengeScores(ctx, response);
            history.remember(ctx, ids);
            List<MissData> misses = response.getContent();
            if (index == null && misses.size() != 1) {
                ctx.sendReply(replyFactory.scoreMissesMessage(ctx, response));
                return;
            }
            if (misses.isEmpty()) {
                ctx.sendReply(PendingMessage.ofMarkdownRaw(at(ctx) + "本成绩没有Miss喵~"));
                return;
            }
            int selectedIndex = index == null ? 1 : index;
            if (selectedIndex > misses.size()) {
                ctx.sendReply(PendingMessage.ofMarkdownRaw(at(ctx) + "Miss序号不在范围内喵(1~" + misses.size() + ")"));
                return;
            }
            var image = OstellaApi.getMissVisualizeResponse(ids.scoreId(), selectedIndex);
            ctx.sendReply(taskCoordinator.imageMessage(image,
                    replyFactory.missImageMessage(ctx, ids.scoreId(), selectedIndex, misses.size())));
        }
    }

    private Integer parseMissIndex(String arg, boolean requirePrefix) {
        String value = arg;
        if (arg.startsWith("#")) {
            value = arg.substring(1);
        } else if (requirePrefix) {
            return null;
        }
        return resolver.parsePositiveInt(value);
    }

    public void handleSnapshot(Context ctx) {
        handleReplayImage(ctx, false);
    }

    public void handleReplayClip(Context ctx) {
        handleReplayImage(ctx, true);
    }

    private void handleReplayImage(Context ctx, boolean animated) {
        String usage = animated ? CommandUsage.REP : CommandUsage.SNAP;
        if (ctx.argumentCount() == 0) {
            ctx.sendReply(at(ctx) + usage);
            return;
        }
        var target = SnapshotSelection.looksLikeSelector(ctx.argument(0))
                ? TargetInput.memory() : TargetInput.readScoreTarget(ctx.args());
        var remembered = history.get(ctx);
        int selectorIndex = target.consumedArgs();
        if ((target.kind() == TargetInput.Kind.MEMORY && remembered == null)
                || ctx.argumentCount() < selectorIndex + 1 || ctx.argumentCount() > selectorIndex + (animated ? 3 : 2)) {
            ctx.sendReply(at(ctx) + usage);
            return;
        }
        final SnapshotSelection selection;
        final xyz.zcraft.seira.command.parse.ReplayWindow window;
        try {
            int next = selectorIndex + 1;
            String offset = next < ctx.argumentCount() && (!animated || ctx.argument(next).endsWith("ms"))
                    ? ctx.argument(next++) : null;
            selection = SnapshotSelection.parse(ctx.argument(selectorIndex), offset);
            window = animated
                    ? xyz.zcraft.seira.command.parse.ReplayWindow.parse(
                    next < ctx.argumentCount()
                            ? ctx.argument(next++)
                            : null
            )
                    : null;
            if (next != ctx.argumentCount()) throw new IllegalArgumentException("参数过多。");
        } catch (IllegalArgumentException e) {
            ctx.sendReply(at(ctx) + e.getMessage() + "\n" + usage);
            return;
        }
        try (var _ = taskCoordinator.beginRequest(ctx, animated ? "Replay GIF" : "Replay Snapshot")) {
            if (target.kind() == TargetInput.Kind.MEMORY
                    && remembered.scoreId() == null && remembered.beatmapId() == null)
                throw new ResolutionException("请指定指令目标成绩喵");
            var ids = targets.score(ctx, target, remembered);
            Long beatmapId = ids.beatmapId();
            Long beatmapsetId = ids.beatmapsetId();
            String scoreId = ids.scoreId();
            var response = animated ? OstellaApi.getReplayClipResponse(scoreId, selection, window)
                    : OstellaApi.getReplaySnapshotResponse(scoreId, selection);
//            collectChallengeScores(ctx, response);
            if (response.getBeatmapId() != null) beatmapId = Long.parseLong(response.getBeatmapId());
            history.remember(ctx, beatmapsetId, beatmapId, scoreId);
            ctx.sendReply(taskCoordinator.imageMessage(response,
                    animated ? replyFactory.replayClipMessage(ctx, scoreId, selection.label())
                            : replyFactory.snapshotImageMessage(ctx, scoreId, selection.label())));
        }
    }

    private ScoreListRequest parseScoreListRequest(Context ctx, String usage) {
        String[] args = ctx.args();
        ScoreListRange range = parseScoreListRange(args[0]);
        if (range == null) {
            ctx.sendReply(PendingMessage.ofMarkdownRaw(at(ctx) + usage));
            return null;
        }

        int nextArg = 1;
        String player;
        if (nextArg < args.length && (resolver.looksLikeMention(args[nextArg]) || resolver.looksLikeUid(args[nextArg]))) {
            player = resolver.player(args[nextArg], ctx.senderUserId());
            nextArg++;
        } else {
            player = resolver.player(null, ctx.senderUserId());
        }

        ScoreFilterArguments.ParseResult filters = ScoreFilterArguments.parse(args, nextArg);
        if (filters.isError()) {
            ctx.sendReply(PendingMessage.ofMarkdownRaw(at(ctx) + filters.errorMessage() + "\n" + CommandUsage.SCORE_FILTERS));
            return null;
        }
        return new ScoreListRequest(range, player, filters);
    }

    public void handleBeatmapScores(Context ctx) {
        var target = ctx.argumentCount() == 0
                ? TargetInput.memory() : TargetInput.read(ctx.args());
        var remembered = history.get(ctx);
        if ((target.kind() == TargetInput.Kind.MEMORY && remembered == null)
                || ctx.argumentCount() - target.consumedArgs() > 1) {
            ctx.sendReply(PendingMessage.ofMarkdownRaw(at(ctx) + CommandUsage.SS));
            return;
        }
        try (var _ = taskCoordinator.beginRequest(ctx, "Beatmap Scores")) {
            long userId;
            if (ctx.argumentCount() - target.consumedArgs() == 0) {
                userId = resolver.requireBind(ctx);
            } else {
                userId = OstellaApi.resolveUid(resolver.player(ctx.argument(target.consumedArgs()), null));
            }
            var ids = targets.beatmap(ctx, target, remembered);
            var response = OstellaApi.getBeatmapUserScores(ids.beatmapId(), userId);
            history.remember(ctx, ids);
            ctx.sendReply(taskCoordinator.imageMessage(response, replyFactory.beatmapMessage(ctx, response)));
        }
    }

    public void handleRemoveScore(Context ctx) {
        String usage = CommandUsage.DEL;

        if (ctx.argumentCount() != 1 || !ctx.argument(0).matches("^(?:loc)?\\d+$")) {
            ctx.sendReply(at(ctx) + usage);
            return;
        }

        final long scoreId = parseScoreId(ctx.argument(0));
        final long userId = resolver.requireBind(ctx);

        try (var _ = taskCoordinator.beginRequest(ctx, "Score")) {
            OstellaApi.removeScore(scoreId, userId);
            ctx.sendReply(at(ctx) + "已清除成绩 `%s` 的记录喵。".formatted(formatScoreId(scoreId)));
        }
    }

    private record ScoreListRequest(ScoreListRange range, String player, ScoreFilterArguments.ParseResult filters) {
    }

    record TbArguments(int days, String target) {
    }

    record ScoreListRange(int start, int end) {
    }
}
