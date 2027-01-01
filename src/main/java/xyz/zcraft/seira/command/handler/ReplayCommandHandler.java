package xyz.zcraft.seira.command.handler;

import xyz.zcraft.seira.api.OstellaApi;
import xyz.zcraft.seira.api.data.VideoRenderRecord;
import xyz.zcraft.seira.bot.data.msg.PendingMessage;
import xyz.zcraft.seira.command.*;
import xyz.zcraft.seira.command.parse.Resolver;
import xyz.zcraft.seira.command.parse.TargetInput;
import xyz.zcraft.seira.command.parse.TargetResolver;
import xyz.zcraft.seira.command.reply.CommandUsage;
import xyz.zcraft.seira.command.reply.ReplyFactory;
import xyz.zcraft.seira.db.UserSettingStore;
import xyz.zcraft.seira.db.UserSettingStore.UserSetting;
import xyz.zcraft.seira.util.TimeDurationParser;

import java.time.Duration;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Predicate;

import static xyz.zcraft.seira.command.reply.ReplyFactory.*;

public final class ReplayCommandHandler {
    private final Resolver resolver;
    private final TargetResolver targets;
    private final TargetHistory history;
    private final TaskCoordinator taskCoordinator;
    private final ReplyFactory replyFactory;
    private final VideoRenderRecord videoRenderRecord;
    private final ReplayResultStore replayResults;
    private final Predicate<String> adminAuthorizer;
    private final InteractionHandler interactionHandler;

    public ReplayCommandHandler(
            Resolver resolver,
            TargetResolver targets,
            TargetHistory history,
            TaskCoordinator taskCoordinator,
            ReplyFactory replyFactory,
            VideoRenderRecord videoRenderRecord,
            ReplayResultStore replayResults,
            Predicate<String> adminAuthorizer, InteractionHandler interactionHandler
    ) {
        this.resolver = resolver;
        this.targets = targets;
        this.history = history;
        this.taskCoordinator = taskCoordinator;
        this.replyFactory = replyFactory;
        this.videoRenderRecord = videoRenderRecord;
        this.replayResults = replayResults;
        this.adminAuthorizer = adminAuthorizer;
        this.interactionHandler = interactionHandler;
    }

    private static String optionLabel(UserSetting setting, String value) {
        // QQ 的指令标签在 show 含半角百分号时可能回退为完整指令。
        if (setting == UserSetting.DIM) return Math.round(Double.parseDouble(value) * 100) + "％";
        return switch (value) {
            case "true" -> "开启";
            case "false" -> "关闭";
            case "default" -> "常规";
            default -> value;
        };
    }

    public void handleReplayConfig(Context ctx) {
        if (ctx.argumentCount() > 2) {
            ctx.sendReply(at(ctx) + "用法：/rconfig [配置项] [可选值]");
            return;
        }

        var stored = UserSettingStore.getAllSettings(ctx.senderUserId());
        StringBuilder message = new StringBuilder(at(ctx) + "当前回放生成设置");
        if (ctx.argumentCount() == 0) {
            UserSetting skin = UserSetting.REPLAY_SKIN;
            String current = stored.getOrDefault(skin.getKey(), skin.getDefaultValue());
            message.append("\n> 回放皮肤：√[").append(current).append("] ").append(cmd("/rskin", "[...]"));
        }
        boolean found = false;
        for (UserSetting setting : UserSetting.values()) {
            if (setting.getLabel() == null) continue;
            if (ctx.argumentCount() > 0 && !setting.getKey().equalsIgnoreCase(ctx.argument(0))) continue;
            found = true;
            String current = setting.current(stored);
            if (ctx.argumentCount() == 2) {
                String value = ctx.argument(1).toLowerCase(java.util.Locale.ROOT);
                if (setting.getOptions().contains(value)) {
                    UserSettingStore.setSetting(ctx.senderUserId(), setting, value);
                    ctx.sendReply(at(ctx) + "已将你的" + setting.getLabel() + "设置为 `" + optionLabel(setting, value)
                            + "` 喵。\n" + cmd("/rconfig", "查看全部设置"));
                    return;
                }
                message.append("\n无效的选项，请从下方选择喵。");
            }
            String command = "/rconfig " + setting.getKey();
            message.append("\n> ").append(setting.getLabel()).append("：");
            boolean compact = ctx.argumentCount() == 0 && setting.getOptions().size() > 3;
            for (String value : setting.getOptions()) {
                boolean selected = value.equals(current);
                if (compact && !selected) continue;
                String link = cmd(command + " " + value, "[" + optionLabel(setting, value) + "]");
                message.append(selected ? "√" + link : link).append(" ");
            }
            if (compact) message.append(cmd(command, "[...]"));
        }
        if (!found) {
            ctx.sendReply(at(ctx) + "未找到该配置项喵。" + cmd("/rconfig", "查看全部设置"));
            return;
        }
        if (ctx.argumentCount() > 0) message.append("\n").append(cmd("/rconfig", "查看全部设置"));
        ctx.sendReply(message.toString());
    }

    public void handleReplaySkins(Context ctx) {
        final var skins = OstellaApi.listReplaySkins()
                .stream()
                .filter(s -> !"default".equals(s))
                .sorted()
                .toList();

        final String current = UserSettingStore.getSetting(ctx.senderUserId(), UserSettingStore.UserSetting.REPLAY_SKIN);

        if (ctx.argumentCount() == 0) {
            StringBuilder sb = new StringBuilder(at(ctx) + "回放渲染皮肤设置:" + "\n > 当前皮肤: `" + current + "`" + "\n> 当前可用皮肤: \n");
            sb.append("> %s\n".formatted(cmd("/rskin #0", "#0 - default")));
            for (int i = 0; i < skins.size(); i++) {
                final int id = i + 1;
                sb.append("> %s\n".formatted(cmd("/rskin #" + id, "#%d - %s".formatted(id, skins.get(i)))));
            }
            ctx.sendReply(sb.toString());
        } else if (ctx.argumentCount() == 1 && ctx.argument(0).matches("^#\\d+$")) {
            final int id = Integer.parseInt(ctx.argument(0).substring(1));
            if (skins.size() < id || id < 0) {
                ctx.sendReply(at(ctx) + "未找到指定的皮肤喵。");
                return;
            }

            final String target = (id == 0 ? "default" : skins.get(id - 1));

            UserSettingStore.setSetting(ctx.senderUserId(), UserSettingStore.UserSetting.REPLAY_SKIN, target);

            ctx.sendReply(at(ctx) + "已将你的回放渲染皮肤设置为 `%s` 喵。".formatted(target));
        } else {
            ctx.sendReply(at(ctx) + "用法：/rskin [#编号]");
        }
    }

    public void handleReplayRender(Context ctx) {
        var target = ctx.argumentCount() == 0 || TimeDurationParser.isTimeRange(ctx.argument(0))
                ? TargetInput.memory() : TargetInput.readScoreTarget(ctx.args());
        var remembered = history.get(ctx);
        if ((target.kind() == TargetInput.Kind.MEMORY && remembered == null)
                || ctx.argumentCount() - target.consumedArgs() > 1) {
            ctx.sendReply(PendingMessage.ofMarkdownRaw(at(ctx) + CommandUsage.R));
            return;
        }

        TimeDurationParser.TimeRange range = null;

        if (ctx.args().length > target.consumedArgs()) {
            try {
                range = TimeDurationParser.parseRange(ctx.args()[target.consumedArgs()]);
            } catch (IllegalArgumentException e) {
                ctx.sendReply(PendingMessage.ofMarkdownRaw(at(ctx) + "无法解析时间范围"));
                return;
            }
        }

        final var renderConfig = UserSettingStore.replayConfig(ctx.senderUserId());

        try (var _ = taskCoordinator.beginRequest(ctx, "Score Render", false)) {
            ctx.sendReply(PendingMessage.ofMarkdownRaw(at(ctx) + "正在获取谱面以及回放文件，请稍作等待喵..."));
            var ids = targets.score(ctx, target, remembered);
            var upload = taskCoordinator.createVideoUploadRequest(ctx);
            var task = OstellaApi.createReplayRenderTask(ids.scoreId(), range, upload, renderConfig);
            history.remember(ctx, ids);
            videoRenderRecord.updateRenderTask(ctx.senderUserId(), task.taskId());
            ctx.sendReply(replyFactory.replayMessage(ctx, task));

            taskCoordinator.finishReplay(ctx, task);
        }
    }

    public void handleReplayInfo(Context ctx) {
        var target = ctx.argumentCount() == 0 || TimeDurationParser.isTimeRange(ctx.argument(0))
                ? TargetInput.memory() : TargetInput.readScoreTarget(ctx.args());
        var remembered = history.get(ctx);
        if ((target.kind() == TargetInput.Kind.MEMORY && remembered == null)
                || ctx.argumentCount() - target.consumedArgs() > 1) {
            ctx.sendReply(PendingMessage.ofMarkdownRaw(at(ctx) + CommandUsage.R));
            return;
        }

        try (var _ = taskCoordinator.beginRequest(ctx, "Replay Info", true)) {
            var ids = targets.score(ctx, target, remembered);
            var replayInfo = OstellaApi.getReplayInfo(ids.scoreId());
            history.remember(ctx, ids);

            if (replayInfo == null) {
                ctx.sendReply(at(ctx) + "此回放没有可用的额外信息喵。");
                return;
            }

            var sb = new StringBuilder(at(ctx));

            sb.append("%s 的回放信息：\n".formatted(s(ids.scoreId())));
            sb.append("> - 客户端版本: %s\n".formatted(replayInfo.clientVersion()));

            sb.append("> - 暂停位置: ");
            if (replayInfo.pauses() == null || replayInfo.pauses().isEmpty()) {
                sb.append("(无暂停)");
            } else {
                sb.append("(%d 次)\n> ".formatted(replayInfo.pauses().size()));
                for (Long pauseMills : replayInfo.pauses()) {
                    final Duration loc = Duration.ofMillis(pauseMills);
                    sb.append("%02d:%02d ".formatted(loc.toMinutes(), loc.toSecondsPart()));
                }
            }
            sb.append("\n");

            ctx.sendReply(sb.toString().trim());
        }
    }

    public void handleShowcaseRender(Context ctx) {
        if (ctx.groupId() == null || ctx.groupId().isBlank()) {
            ctx.sendReply(PendingMessage.ofMarkdownRaw(at(ctx) + "/rsc 仅支持群聊使用。"));
            return;
        }

        var target = ctx.argumentCount() == 0 || ctx.argument(0).startsWith("+") || ctx.argument(0).startsWith("=")
                ? TargetInput.memory() : TargetInput.read(ctx.args());
        var remembered = history.get(ctx);
        if (target.kind() == TargetInput.Kind.MEMORY && remembered == null) {
            ctx.sendReply(PendingMessage.ofMarkdownRaw(at(ctx) + CommandUsage.RSC));
            return;
        }

        String extraUidArg = null;

        int i = target.consumedArgs();

        if (i < ctx.args().length) {
            if (ctx.args()[i].startsWith("+") || ctx.args()[i].startsWith("=")) {
                extraUidArg = ctx.query().substring(Math.max(ctx.query().indexOf("+"), ctx.query().indexOf("=")));
            } else {
                ctx.sendReply(PendingMessage.ofMarkdownRaw(at(ctx) + CommandUsage.RSC));
                return;
            }
        }

        String localScoreId = target.kind() != TargetInput.Kind.MEMORY
                ? target.kind() == TargetInput.Kind.SCORE ? target.id() : null
                : remembered.scoreId();
        boolean localScore = localScoreId != null && localScoreId.startsWith("loc");
        var participants = new java.util.LinkedHashSet<String>();
        if (!(localScore && extraUidArg == null)) {
            if (extraUidArg == null || extraUidArg.trim().startsWith("+")) {
                var groupUids = xyz.zcraft.seira.db.UserDataStore.findBoundUidsByGroup(ctx.groupId());
                if (groupUids.isEmpty()) {
                    ctx.sendReply(PendingMessage.ofMarkdownRaw(at(ctx) + "本群还没有已绑定的玩家，请先使用 /bind"));
                    return;
                }
                groupUids.stream().map(String::valueOf).forEach(participants::add);
            }
            if (extraUidArg != null) {
                String body = extraUidArg.trim().substring(1).trim();
                if (body.isEmpty()) {
                    ctx.sendReply(PendingMessage.ofMarkdownRaw(at(ctx) + "追加ID列表不能为空。"));
                    return;
                }
                for (String token : body.split(",")) {
                    if (token.trim().matches("[us]?[0-9]+")) {
                        participants.add(token.trim());
                    } else if (resolver.looksLikeMention(token)) {
                        String player = resolver.player(token, ctx.senderUserId());
                        long uid = OstellaApi.resolveUid(player);
                        participants.add("u" + uid);
                    } else {
                        ctx.sendReply(PendingMessage.ofMarkdownRaw(at(ctx) + "追加ID列表包含非法值。"));
                        return;
                    }
                }
            }
        }

        final var renderConfig = UserSettingStore.replayConfig(ctx.senderUserId());

        try (var _ = taskCoordinator.beginRequest(ctx, "Showcase Render", false)) {
            ctx.sendReply(PendingMessage.ofMarkdownRaw(at(ctx) + "正在获取谱面以及回放文件，请稍作等待喵..."));
            var resolved = targets.beatmap(ctx, target, remembered);
            var upload = taskCoordinator.createVideoUploadRequest(ctx);
            String[] scoreTargets = participants.toArray(String[]::new);
            if (localScore) {
                var ids = new java.util.LinkedHashSet<String>();
                ids.add("s" + localScoreId);
                java.util.Collections.addAll(ids, scoreTargets);
                scoreTargets = ids.toArray(String[]::new);

            }
            var task = OstellaApi.createReplayShowcaseTask(resolved.beatmapId(), scoreTargets, upload, renderConfig);
            history.remember(ctx, resolved);
            videoRenderRecord.updateRenderTask(ctx.senderUserId(), task.taskId());
            ctx.sendReply(replyFactory.replayMessage(ctx, task));

            taskCoordinator.finishReplay(ctx, task);
        }
    }

    public void handleRenderStat(Context ctx) {
        if (ctx.args().length != 1 && ctx.args().length != 0) {
            ctx.sendReply(PendingMessage.ofMarkdownRaw(at(ctx) + "用法：/rstat [任务ID]"));
            return;
        }

        String jobId;
        if (ctx.args().length == 0) {
            if (videoRenderRecord.hasRenderTask(ctx.senderUserId())) {
                jobId = videoRenderRecord.getRenderTask(ctx.senderUserId());
            } else {
                ctx.sendReply(PendingMessage.ofMarkdownRaw(at(ctx) + "未找到渲染请求"));
                return;
            }
        } else {
            jobId = ctx.args()[0];
        }

        ctx.sendReply(replyFactory.replayStatMessage(ctx, jobId, OstellaApi.getRenderStat(jobId)));
    }

    public void handleRenderGet(Context ctx) {
        if (ctx.args().length != 1 && ctx.args().length != 0) {
            ctx.sendReply(PendingMessage.ofMarkdownRaw(at(ctx) + "用法：/rget [任务ID]"));
            return;
        }

        String jobId;
        if (ctx.args().length == 0) {
            if (videoRenderRecord.hasRenderTask(ctx.senderUserId())) {
                jobId = videoRenderRecord.getRenderTask(ctx.senderUserId());
            } else {
                ctx.sendReply(PendingMessage.ofMarkdownRaw(at(ctx) + "未找到渲染请求"));
                return;
            }
        } else {
            jobId = ctx.args()[0];
        }

        OstellaApi.ReplayRenderResult replayResult = replayResults.get(jobId);
        if (replayResult != null) {
            PendingMessage video = taskCoordinator.replayVideoMessage(replayResult);
            ctx.sendReply(video);
        } else {
            ctx.sendReply(at(ctx) + "回放渲染未完成喵。");
        }
    }

    public void handleRenderCancel(Context ctx) {
        if (ctx.args().length != 1) {
            ctx.sendReply(PendingMessage.ofMarkdownRaw(at(ctx) + CommandUsage.RCANCEL));
            return;
        }

        String jobId = ctx.args()[0];
        try {
            if (!UUID.fromString(jobId).toString().equalsIgnoreCase(jobId)) {
                throw new IllegalArgumentException("Non-canonical UUID");
            }
        } catch (IllegalArgumentException e) {
            ctx.sendReply(PendingMessage.ofMarkdownRaw(at(ctx) + "渲染任务 ID 格式无效。\n" + CommandUsage.RCANCEL));
            return;
        }

        final String owner = videoRenderRecord.getTaskOwner(jobId);
        if (owner != null) {
            if (!owner.equalsIgnoreCase(ctx.senderUserId())
                    && !adminAuthorizer.test(ctx.senderUserId())) {
                ctx.sendReply(PendingMessage.ofMarkdownRaw(at(ctx) + "你无权取消此任务喵。"));
                return;
            }
        }

        var result = OstellaApi.cancelReplayRender(jobId);
        String status = Objects.toString(result.getStatus(), "unknown").toLowerCase();
        String message = switch (status) {
            case "canceled" -> "回放渲染已取消。";
            case "done" -> "该回放已经渲染完成，无法取消。";
            case "failed" -> "该回放渲染已经失败，无需取消。";
            case "timeout" -> "该回放渲染已经超时，无需取消。";
            default -> "该回放当前状态为 `" + status + "`，无法取消。";
        };
        if ("canceled".equals(status)) {
            replayResults.remove(jobId);
            videoRenderRecord.removeRenderTask(ctx.senderUserId(), jobId);
        }
        ctx.sendReply(PendingMessage.ofMarkdownRaw(at(ctx) + message));
    }
}
