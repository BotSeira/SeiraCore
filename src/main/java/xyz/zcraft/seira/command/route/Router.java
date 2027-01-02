package xyz.zcraft.seira.command.route;

import lombok.Getter;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import xyz.zcraft.seira.addpp.AddPpApi;
import xyz.zcraft.seira.agent.AgentChatHandler;
import xyz.zcraft.seira.agent.memory.MemoryService;
import xyz.zcraft.seira.ai.LegacyAiChatHandler;
import xyz.zcraft.seira.ai.provider.ChatProviders;
import xyz.zcraft.seira.api.ApiRequestException;
import xyz.zcraft.seira.api.data.OsuToken;
import xyz.zcraft.seira.api.data.VideoRenderRecord;
import xyz.zcraft.seira.bot.MessageSender;
import xyz.zcraft.seira.bot.QQApi;
import xyz.zcraft.seira.bot.data.Attachment;
import xyz.zcraft.seira.bot.data.GroupBotState;
import xyz.zcraft.seira.bot.data.MsgElem;
import xyz.zcraft.seira.bot.data.QQUser;
import xyz.zcraft.seira.bot.data.msg.PendingMessage;
import xyz.zcraft.seira.command.*;
import xyz.zcraft.seira.command.handler.*;
import xyz.zcraft.seira.command.parse.CommandParser;
import xyz.zcraft.seira.command.parse.Resolver;
import xyz.zcraft.seira.command.parse.TargetResolver;
import xyz.zcraft.seira.command.reply.ReplyFactory;
import xyz.zcraft.seira.config.AppConfig;
import xyz.zcraft.seira.data.UploadedImage;
import xyz.zcraft.seira.db.UserDataStore;
import xyz.zcraft.seira.rankguess.RankGuessGameService;
import xyz.zcraft.seira.services.AiPermission;
import xyz.zcraft.seira.services.BindService;
import xyz.zcraft.seira.services.McMessageService;
import xyz.zcraft.seira.services.WebServer;
import xyz.zcraft.seira.util.AdminRegistry;
import xyz.zcraft.seira.util.NoticesHelper;
import xyz.zcraft.seira.util.OsuAuthHelper;
import xyz.zcraft.seira.watch.MPWatchService;
import xyz.zcraft.seira.watch.ScoreWatchService;
import xyz.zcraft.seira.whatif.WhatIfApi;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.*;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Supplier;

import static xyz.zcraft.seira.command.reply.ReplyFactory.at;

public class Router {
    private static final Logger LOG = LogManager.getLogger(Router.class);
    @Getter
    private static volatile Context lastContext = null;
    private final Supplier<AppConfig> configSupplier;
    private final TaskCoordinator taskCoordinator;
    private final OsuAuthHelper authHelper;
    private final CommandParser commandParser;
    private final CommandRegistry commandRegistry;
    private final DebugRoutes debugRoutes;
    private final Runnable commandMetric;
    private final CommandHandler unknownCommand;
    private final Executor commandExecutor;
    private final Executor reportExecutor;
    private final Supplier<QQUser> selfSupplier;
    private final AgentChatHandler aiChatHandler;
    @SuppressWarnings("deprecation")
    private final LegacyAiChatHandler legacyAiChatHandler;
    private final InteractionHandler interactionHandler;
    private final McMessageService mcMessageService;
    private final MessageSender messageSender;

    public Router(
            MessageSender messageSender, Supplier<AppConfig> configSupplier, AdminRegistry admins,
            WebServer webServer, ScoreWatchService watchService, MPWatchService mpWatchService,
            RankGuessGameService rankGuessGameService, Executor commandExecutor,
            Runnable commandMetric, Function<byte[], UploadedImage> imageUploader, Supplier<QQUser> selfSupplier,
            AgentChatHandler agentHandler, InteractionHandler interactionHandler,
            BindService bindService, McMessageService mcMessageService, Function<String, GroupBotState> botStateGetter
    ) {
        AppConfig startupConfig = configSupplier.get();
        ReplayResultStore replayResults = new ReplayResultStore();
        this.messageSender = messageSender;
        this.configSupplier = java.util.Objects.requireNonNull(configSupplier);
        this.commandExecutor = commandExecutor;
        this.reportExecutor = Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().daemon().name("seira-exception-reporter").factory()
        );
        this.commandMetric = java.util.Objects.requireNonNull(commandMetric);
        this.selfSupplier = selfSupplier;
        this.interactionHandler = interactionHandler;
        this.mcMessageService = mcMessageService;
        this.aiChatHandler = agentHandler;
        this.authHelper = new OsuAuthHelper(startupConfig.binding());
        this.taskCoordinator = new TaskCoordinator(messageSender, replayResults, this::reportException);
        ReplyFactory replyFactory = new ReplyFactory(configSupplier, interactionHandler);
        Resolver resolver = new Resolver();
        TargetResolver targetResolver = new TargetResolver(resolver, this::getAccessTokenFor);
        TargetHistory history = new TargetHistory();
        VideoRenderRecord videoRenderRecord = new VideoRenderRecord();
        WhatIfApi rankPpService = new WhatIfApi(startupConfig.ostella().endpoint(), startupConfig.ostella().token());

        BindingCommandHandler bindingCommands = new BindingCommandHandler(startupConfig, replyFactory, bindService);
        ScoreCommandHandler scoreCommands = new ScoreCommandHandler(
                resolver, targetResolver, history, taskCoordinator, replyFactory
        );
        BeatmapCommandHandler beatmapCommands = new BeatmapCommandHandler(
                resolver, targetResolver, history, taskCoordinator, replyFactory, videoRenderRecord, this::getAccessTokenFor
        );
        SocialCommandHandler socialCommands = new SocialCommandHandler(
                resolver, targetResolver, authHelper, taskCoordinator, replyFactory, this::getAvatar
        );
        ReplayCommandHandler replayCommands = new ReplayCommandHandler(
                resolver, targetResolver, history, taskCoordinator, replyFactory, videoRenderRecord, replayResults, admins::isAdmin,
                interactionHandler
        );
        GeneralCommandHandler generalCommands = new GeneralCommandHandler(
                messageSender, taskCoordinator, replyFactory, resolver, targetResolver, history, admins::isAdmin
        );

        MinecraftCommandHandler minecraftCommands = new MinecraftCommandHandler(
                messageSender, taskCoordinator, replyFactory, resolver, targetResolver, history, admins::isAdmin, mcMessageService
        );

        WatchCommandHandler watchCommands = new WatchCommandHandler(
                resolver, taskCoordinator, watchService, admins::isAdmin
        );


//        ChallengeCommandHandler challengeCommands = new ChallengeCommandHandler(
//                challengeService, UserDataStore::findBoundUid, admins::isAdmin
//        );

        SpecificScoreWatchCommandHandler specificScoreWatchCommands = new SpecificScoreWatchCommandHandler(
                taskCoordinator, watchService
        );

        MPWatchCommandHandler multiplayerRoomWatchCommands = new MPWatchCommandHandler(
                taskCoordinator, resolver, mpWatchService, authHelper::updateTokenAndGet
        );

        RankGuessCommandHandler rankGuessCommands = new RankGuessCommandHandler(
                taskCoordinator, replyFactory, rankGuessGameService, resolver, admins::isAdmin, this::getAvatar, imageUploader, rankPpService
        );

        NcmHandler ncmHandler = new NcmHandler(
                messageSender, taskCoordinator, replyFactory, resolver, targetResolver, history, admins::isAdmin
        );

        this.unknownCommand = generalCommands::handleUnknown;

        WhatIfCommandHandler whatIfCommands = new WhatIfCommandHandler(rankPpService);

        AddPpCommandHandler addPpCommands = new AddPpCommandHandler(
                new AddPpApi(startupConfig.ostella().endpoint(), startupConfig.ostella().token()), resolver, targetResolver, history
        );

        GachaCommandHandler gachaCommands = new GachaCommandHandler(
                messageSender, taskCoordinator, replyFactory, resolver, targetResolver, history, admins::isAdmin
        );

        this.commandParser = new CommandParser(resolver::sanitize);

        this.commandRegistry = createCommandRegistry(
                bindingCommands, scoreCommands, beatmapCommands, socialCommands,
                replayCommands, generalCommands, watchCommands, specificScoreWatchCommands,
                multiplayerRoomWatchCommands, rankGuessCommands, aiChatHandler,
                whatIfCommands, addPpCommands, ncmHandler, minecraftCommands,
                gachaCommands
        );

        this.debugRoutes = new DebugRoutes(
                configSupplier, messageSender, replyFactory, taskCoordinator,
                authHelper, admins::isAdmin, unknownCommand, interactionHandler
        );

        //noinspection deprecation
        this.legacyAiChatHandler = new LegacyAiChatHandler(
                resolver,
                ChatProviders.newHiAgentChatProvider(configSupplier.get().llm()),
                admins::isAdmin,
                botStateGetter,
                messageSender
        );
    }

    private static CommandRegistry createCommandRegistry(
            BindingCommandHandler bindingCommands, ScoreCommandHandler scoreCommands,
            BeatmapCommandHandler beatmapCommands, SocialCommandHandler socialCommands,
            ReplayCommandHandler replayCommands, GeneralCommandHandler generalCommands,
            WatchCommandHandler watchCommands, SpecificScoreWatchCommandHandler specificScoreWatchCommands,
            MPWatchCommandHandler multiplayerRoomWatchCommands,
            RankGuessCommandHandler rankGuessCommands, AgentChatHandler aiChatHandler, WhatIfCommandHandler whatIfCommands,
            AddPpCommandHandler addPpCommands, NcmHandler ncmHandler,
            MinecraftCommandHandler minecraftCommands, GachaCommandHandler gachaCommands
    ) {
        return CommandRegistry.builder()
                .register(bindingCommands::handleBind, "bind")
                .register(bindingCommands::handleUnbind, "unbind")
                .register(bindingCommands::handleClearHistory, "clearhistory")
                .register(scoreCommands::handleRandomBest, "rbp")
                .register(scoreCommands::handleBests, "bp", "bs")
                .register(scoreCommands::handleDerankedBests, "bd", "debp")
                .register(scoreCommands::handlePpCalculators, "ppcalc")
                .register(scoreCommands::handleReworkedBests, "rework")
                .register(beatmapCommands::handleDaily, "daily")
                .register(socialCommands::handleMultiplayer, "mp")
                .register(ctx -> scoreCommands.handleRecentScores(ctx, true), "rs")
                .register(ctx -> scoreCommands.handleRecentScores(ctx, false), "rp", "ps")
                .register(scoreCommands::handleTodayBest, "tb")
                .register(beatmapCommands::handleBeatmap, "m")
                .register(beatmapCommands::handleBma, "bma")
                .register(beatmapCommands::handleAp, "ap")
                .register(ncmHandler::handleNcm, "ncm")
                .register(ncmHandler::handleNcmPlaylist, "ncmp")
                .register(ncmHandler::handleNcmUpdate, "ncmu")
                .register(beatmapCommands::handleBeatmapPreview, "bpv", "mv")
                .register(beatmapCommands::handleBeatmapBg, "bgp", "mbg")
                .register(ctx -> socialCommands.handleF(ctx, !ctx.inGroup()), "f", "fuck")
                .register(socialCommands::handleFriendStatus, "mu")
                .register(ctx -> socialCommands.handleF(ctx, true), "fall")
                .register(socialCommands::handleSupporterStatus, "sup")
                .register(socialCommands::handleFclear, "fclear")
                .register(beatmapCommands::handleDownloadSet, "dl")
                .register(scoreCommands::handleSingleScore, "s")
                .register(scoreCommands::handleSingleReworkedScore, "res")
                .register(scoreCommands::handleRemoveScore, "del")
                .register(scoreCommands::handleBeatmapScores, "ss")
                .register(scoreCommands::handleBeatmapScore, "sm")
                .register(scoreCommands::handleScoreAnalysis, "sa")
                .register(scoreCommands::handleMissAnalysis, "ma")
                .register(scoreCommands::handleSnapshot, "snap", "snapshot")
                .register(scoreCommands::handleReplayClip, "rep")
                .register(replayCommands::handleReplayRender, "r")
                .register(replayCommands::handleReplayInfo, "rinfo")
                .register(replayCommands::handleReplaySkins, "rskin")
                .register(replayCommands::handleReplayConfig, "rconfig")
                .register(replayCommands::handleShowcaseRender, "rsc")
                .register(beatmapCommands::handleBeatmapset, "ms")
                .register(beatmapCommands::handleSearchSet, "sms")
                .register(socialCommands::handleLeaderboard, "lb")
                .register(generalCommands::handleStat, "stat")
                .register(generalCommands::handleUserInfo, "u")
                .register(generalCommands::handleUserEtx, "etx")
                .register(generalCommands::handleUserStat, "ux")
                .register(generalCommands::handleUserAvatar, "o")
                .register(generalCommands::handleLuck, "luck")
                .register(whatIfCommands::handleWhatIf, "whatif")
                .register(addPpCommands::handleAddPp, "addpp")
                .register(generalCommands::handleRoll, "roll", "?")
                .register(replayCommands::handleRenderStat, "rstat")
                .register(replayCommands::handleRenderGet, "rget")
                .register(replayCommands::handleRenderCancel, "rcancel")
                .register(generalCommands::handleInspect, "inspect")
                .register(generalCommands::handleHelp, "help")
                .register(generalCommands::handleUsages, "usages")
                .register(generalCommands::handleFaq, "faq")
                .register(watchCommands::handleWatch, "watch")
//                .register(challengeCommands::handleChallenge, "gch")
                .register(specificScoreWatchCommands::handleWx, "wx")
                .register(multiplayerRoomWatchCommands::handleMpWatch, "mpwatch", "mpw")
                .register(multiplayerRoomWatchCommands::handleRomAI, "romai")
                .register(gachaCommands::handleGacha, "gacha")
//                .register(dcsCommands::handleDcs, "dcs")
                .register(rankGuessCommands::handleRankGuess, "rg")
                .register(generalCommands::handleNotice, "notice")
                .register(aiChatHandler::handleAi, "ai")
                .register(minecraftCommands::handleMc, "mc")
                .register(minecraftCommands::handleMcRcon, "mcrcon")
                .register(minecraftCommands::handleMcExec, "mcexec")
                .register(minecraftCommands::handleMcBind, "mcbind")
                .register(generalCommands::handleBurningText, "burning", "burn", "🔥")
                .register(generalCommands::handleRemoveMember, "rm")
                .build();
    }

    private void reportException(Context ctx, Exception ex) {
        reportExecutor.execute(() -> {
            for (String s : configSupplier.get().seira().exceptionReports()) {
                s = s.toUpperCase(Locale.ROOT);
                StringWriter sw = new StringWriter();
                ex.printStackTrace(new PrintWriter(sw));
                String stackTrace = sw.toString();
                String detail = "";
                if (ex instanceof ApiRequestException apiEx) {
                    detail = "\n详细信息：\n```json\n" + apiEx.getBodyRaw() + "\n```";
                }
                String message = """
                        处理指令时发生错误：
                        目标：`%s`
                        指令：
                        ```text
                        %s
                        ```
                        错误：
                        ```text
                        %s
                        ```
                        %s
                        """.formatted(ctx.senderUserId() + "@" + ctx.groupId(), ctx.rawContent(), stackTrace, detail).trim();
                if (s.regionMatches(true, 0, "GROUP:", 0, "GROUP:".length())) {
                    messageSender.sendGroupMarkdown(s.substring("GROUP:".length()), message);
                } else if (s.regionMatches(true, 0, "PRIVATE:", 0, "PRIVATE:".length())) {
                    messageSender.sendPrivateMarkdown(s.substring("PRIVATE:".length()), message);
                } else {
                    LOG.warn("Unknown exception report destination {}", s);
                }
            }
        });
    }

    private String getAvatar(String openId) {
        return QQApi.getAvatarUrl(configSupplier.get().qq().appId(), openId);
    }

    public void onPrivateMessageReceived(
            String userId, String messageId, String rawContent,
            String msgIdx, List<Attachment> attachments, List<MsgElem> msgElems
    ) {
        handleMessageReceived(
                userId, null, userId, messageId,
                rawContent, false, msgIdx, attachments, msgElems,
                null, null,
                null, Map.of()
        );
    }

    public void rememberMentionNames(String groupId, java.util.Map<String, String> names) {
        aiChatHandler.rememberNames(groupId, names);
    }

    public void onGroupMessageReceived(
            String groupId, String senderUserId,
            String messageId, String rawContent,
            String msgIdx, List<Attachment> attachments,
            List<MsgElem> msgElems, String nickname, String groupNickname,
            String memberRole, Map<String, String> nicks
    ) {
        handleMessageReceived(
                groupId, groupId, senderUserId, messageId,
                rawContent, true, msgIdx, attachments, msgElems,
                nickname, groupNickname, memberRole, nicks
        );
    }

    private void handleMessageReceived(
            String targetId, String groupId, String userId, String messageId, String rawContent,
            boolean groupMessage, String msgIdx, List<Attachment> attachments, List<MsgElem> msgElems,
            String nickname, String groupNickname, String memberRole, Map<String, String> nicks
    ) {
        AtomicInteger messageSeqCounter = new AtomicInteger(1);
        try {
            final boolean group = groupMessage && groupId != null && !groupId.isBlank();
            if (group && userId != null && !userId.isBlank()) {
                UserDataStore.upsertGroupMember(groupId, userId);
                mcMessageService.tryForwardMessage(groupId, groupNickname, Resolver.parseQqMeme(rawContent), nicks);
            }

            rawContent = rawContent == null ? "" : rawContent.trim();

            String msgToRecord = rawContent;

            boolean beingAt = false;

            AppConfig config = configSupplier.get();
            final String selfAt = "<@" + config.qq().selfId() + ">";

            if (rawContent.contains(selfAt)) {
                beingAt = true;
                msgToRecord = msgToRecord.replace(selfAt, "@Seira");
            }

            if (rawContent.startsWith(selfAt)) {
                rawContent = rawContent.substring(selfAt.length()).trim();
            }

            msgToRecord = Resolver.parseQqMeme(msgToRecord);

            final QQUser qqUser = selfSupplier.get();
            if (qqUser != null) {
                final String selfLiteralAt = "@" + qqUser.username();

                if (rawContent.contains(selfLiteralAt)) {
                    beingAt = true;
                }

                if (rawContent.startsWith(selfLiteralAt)) {
                    rawContent = rawContent.substring(selfLiteralAt.length()).trim();
                }
            }

            CommandParser.ParseResult parseResult = commandParser.parse(
                    rawContent, userId, groupId, messageId, nickname, groupNickname, memberRole, nicks
            );

            if (parseResult.status() == CommandParser.ParseResult.Status.IGNORED) {
                return;
            }

            final boolean activatedAi = aiChatHandler.enabled(groupId);

            var parsed = parseResult.context();
            boolean contextCommand = parsed != null && ("ai".equals(parsed.command()) || "mcrcon".equals(parsed.command()))
                    || MemoryService.sensitive(msgToRecord);
            if (group && activatedAi && !contextCommand) {
                String body = msgToRecord;
                if (attachments != null && !attachments.isEmpty()) body += " [附件]";
                String quote = AgentChatHandler.getRefContent(msgElems);
                if (quote != null) body += "\n[引用] " + quote;
                aiChatHandler.recordMessage(groupId, messageId, userId,
                        groupNickname == null || groupNickname.isBlank() ? nickname : groupNickname,
                        parseResult.status() == CommandParser.ParseResult.Status.TEXT ? "user" : "command", body, null);
            }
            if (group && activatedAi && !contextCommand && !(beingAt && parseResult.status() == CommandParser.ParseResult.Status.TEXT)) {
                aiChatHandler.recordHistory(groupId, messageId, userId, nickname, groupNickname, msgToRecord, attachments, msgElems);
                legacyAiChatHandler.recordHistory(groupId, nickname, userId, msgToRecord);
            }

            if (parseResult.status() == CommandParser.ParseResult.Status.TEXT) {
                ReplyChannel replies = taskCoordinator.openReplyChannel(
                        targetId, messageId, groupMessage, false, msgIdx
                );

                if (beingAt && activatedAi && !contextCommand) {
                    if (!AiPermission.doUseLegacy()) {
                        aiChatHandler.handleChat(parseResult.context()
                                .withRecorder(s -> {
                                    aiChatHandler.recordMessage(groupId, null, null, "Seira", "assistant", s, messageId);
                                    mcMessageService.tryForwardMessage(groupId, "Seira", s, nicks);
                                })
                                .withReplies(replies), msgToRecord, attachments, msgElems);
                    } else {
                        legacyAiChatHandler.handleChat(
                                parseResult.context()
                                        .withReplies(replies)
                                        .withRecorder(s -> {
                                            aiChatHandler.recordMessage(groupId, null, null, "Seira", "assistant", s, messageId);
                                            legacyAiChatHandler.recordHistory(groupId, "Seira(你)", "", s);
                                        }),
                                msgToRecord,
                                msgElems
                        );
                    }
                }
                return;
            }

            ReplyChannel replies = taskCoordinator.openReplyChannel(
                    targetId, messageId, groupMessage, config.seira().queueMessageInGroup(), msgIdx
            );

            if (parseResult.status() == CommandParser.ParseResult.Status.EMPTY_COMMAND) {
                if (!group) {
                    replies.sendReply(PendingMessage.ofString("请输入指令。使用/help获取帮助。"));
                }
                return;
            }

            Context command = parseResult.context().withReplies(replies);
            Context context = group && activatedAi && !contextCommand
                    ? command.withRecorder(content -> {
                try {
                    if (MemoryService.sensitive(content)) return;
                    aiChatHandler.recordMessage(groupId, null, null, "Seira", "command_result", content, messageId);
                    aiChatHandler.recordCommandResult(groupId, command.command(), content);
                } catch (RuntimeException e) {
                    LOG.warn("Failed to record command reply for {}", messageId, e);
                }
            })
                    : command;

            commandExecutor.execute(() -> {
                try {
                    LOG.info("Routing {} message : {}", groupMessage ? "group" : "private", context.rawContent());
                    dispatch(context);
                    NoticesHelper.checkNotices(context);
                } catch (Exception e) {
                    context.sendReply(PendingMessage.ofMarkdownRaw(at(context) + taskCoordinator.resolveErrorMessage(context, e)));
                    LOG.error("Failed to process inbound message {}", messageId, e);
                }
            });
        } catch (Exception e) {
            taskCoordinator.sendOutboundMessage(targetId, messageId, groupMessage, PendingMessage.ofString("处理指令时发生错误，请稍后再试。"), messageSeqCounter);
            LOG.error("Failed to process inbound message {}", messageId, e);
        }
    }

    private void dispatch(Context ctx) {
        lastContext = ctx;
        commandMetric.run();
        if (ctx.command().startsWith("debug.")) {
            debugRoutes.routeDebug(ctx);
            return;
        }
        commandRegistry.dispatch(ctx, unknownCommand);
    }

    @SuppressWarnings("unused")
    public Set<String> registeredCommands() {
        return commandRegistry.registeredCommands();
    }

    private String getAccessTokenFor(String openId) {
        return Optional.ofNullable(authHelper.updateTokenAndGet(openId))
                .map(OsuToken::accessToken)
                .orElse(null);
    }

    public void sendAttachmentUploadMessage(String openId, String msgId, PendingMessage s) {
        taskCoordinator.sendOutboundMessage(openId, msgId, false, s, new AtomicInteger(10));
    }

}
