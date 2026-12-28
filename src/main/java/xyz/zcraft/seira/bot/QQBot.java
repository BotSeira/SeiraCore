package xyz.zcraft.seira.bot;

import com.google.gson.Gson;
import lombok.Getter;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import xyz.zcraft.seira.agent.AgentChatHandler;
import xyz.zcraft.seira.bot.data.*;
import xyz.zcraft.seira.challenge.ChallengeService;
import xyz.zcraft.seira.challenge.OstellaChallengeApi;
import xyz.zcraft.seira.challenge.SqliteChallengeStore;
import xyz.zcraft.seira.command.AttachmentHandler;
import xyz.zcraft.seira.command.InteractionHandler;
import xyz.zcraft.seira.command.route.Router;
import xyz.zcraft.seira.config.AppConfig;
import xyz.zcraft.seira.config.RuntimeConfig;
import xyz.zcraft.seira.console.ConsoleCommandProcessor;
import xyz.zcraft.seira.console.ConsoleRuntimeControl;
import xyz.zcraft.seira.console.OstellaCacheControlClient;
import xyz.zcraft.seira.db.UserDataStore;
import xyz.zcraft.seira.discord.DiscordBridgeService;
import xyz.zcraft.seira.rankguess.RankGuessGameService;
import xyz.zcraft.seira.services.*;
import xyz.zcraft.seira.util.AdminRegistry;
import xyz.zcraft.seira.util.ApplicationExecutors;
import xyz.zcraft.seira.util.ShutdownRequest;
import xyz.zcraft.seira.util.TokenManager;
import xyz.zcraft.seira.watch.*;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

public class QQBot implements AutoCloseable, ConsoleRuntimeControl {
    private static final Logger LOG = LogManager.getLogger(QQBot.class);
    final AtomicReference<QQUser> self = new AtomicReference<>();
    @Getter
    private final TokenManager tokenManager;
    @Getter
    private final CosService cos;
    @Getter
    private final MessageSender sender;
    private final ScoreWatchService watchService;
    private final ChallengeService challengeService;
    private final MPWatchService mpWatchService;
    private final RankGuessGameService rankGuessGameService;
    private final AgentChatHandler agentHandler;
    private final RealtimeServiceInterruptionNotifier interruptionNotifier;
    private final DiscordBridgeService discordBridgeService;
    private final AppConfig startupConfig;
    private final Router router;
    private final AttachmentHandler attachmentHandler;
    private final ApplicationExecutors executors;
    private final OstellaCacheControlClient cacheControlClient;
    private final AtomicBoolean running = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicReference<WSClient> activeClient = new AtomicReference<>();
    private final ShutdownRequest shutdownRequest = new ShutdownRequest(this::prepareStop, this::stop, Duration.ofSeconds(10));
    private final InteractionHandler interactionHandler;
    private final RuntimeConfig runtimeConfig;
    private volatile Thread runnerThread;

    public QQBot(
            RuntimeConfig runtimeConfig,
            AdminRegistry admins,
            WebServer webServer,
            ApplicationExecutors executors,
            BindService bindService,
            AtomicReference<MessageSender> senderRef,
            McMessageService mcMessageService
    ) {
        LOG.info("Initializing QQBot");
        this.runtimeConfig = runtimeConfig;
        AppConfig config = runtimeConfig.current();
        this.startupConfig = config;
        this.executors = executors;
        this.cacheControlClient = new OstellaCacheControlClient(config.ostella().endpoint(), config.ostella().token());

        LOG.info("Authorizing QQ API");
        this.tokenManager = new TokenManager(config.qq().appId(), config.qq().appSecret());

        LOG.info("Initializing COS service");
        this.cos = new CosService(config.cos());

        this.sender = new MessageSender(tokenManager, cos);

        senderRef.set(sender);

        this.interruptionNotifier = new RealtimeServiceInterruptionNotifier(sender);

        LOG.info("Initializing Discord bridge service");
        this.discordBridgeService = new DiscordBridgeService(config.discord(), config.bridge(), sender);

        LOG.info("Initializing score watch service");
        ScoreWatchApi scoreWatchApi = new ScoreWatchApi(config.ostella().endpoint(), config.ostella().token());
        this.watchService = new ScoreWatchService(
                scoreWatchApi,
                new WatchScoreNotifier(sender),
                new SpecificScoreNotifier(sender),
                new SqliteSpecificScoreWatchStore(),
                Duration.ofMinutes(config.seira().effectiveSpecificWatchIntervalMinutes())
        );
        this.challengeService = new ChallengeService(
                new OstellaChallengeApi(config.ostella().endpoint(), config.ostella().token()),
                new SqliteChallengeStore(),
                (group, openId, uid) -> UserDataStore.isGroupMember(group, openId)
                        && java.util.Objects.equals(UserDataStore.findBoundUid(openId), uid),
                (group, message) -> sender.sendGroupMarkdown(group, message) != null);

        LOG.info("Initializing multiplayer room watch service");
        this.mpWatchService = new MPWatchService(
                new MPWatchApi(config.ostella().endpoint(), config.ostella().token()),
                new MPNotifier(sender),
                Duration.ofSeconds(config.seira().effectiveMultiplayerWatchIntervalSeconds())
        );


        LOG.info("Initializing rank guess service");
        this.rankGuessGameService = new RankGuessGameService();

        LOG.info("Initializing agents service");
        var agentAuth = new xyz.zcraft.seira.util.OsuAuthHelper(config.binding());
        this.agentHandler = new AgentChatHandler(
                admins::isAdmin,
                config.agent(),
                openId -> {
                    var token = agentAuth.updateTokenAndGet(openId);
                    return token == null ? null : token.accessToken();
                },
                config.ostella(),
                config.asteroid(),
                group -> QQApi.getGroupBotState(tokenManager.getToken(), group),
                (groupId, url, fileName) -> QQApi.uploadGroupFileByParts(tokenManager.getToken(), groupId, url, fileName),
                tokenManager,
                this::getAvatar,
                this.cos
        );

        this.attachmentHandler = new AttachmentHandler(executors.attachmentDownloads());

        this.interactionHandler = new InteractionHandler(tokenManager);

        this.router = new Router(
                sender,
                runtimeConfig::current,
                admins,
                webServer,
                watchService,
                challengeService,
                mpWatchService,
                discordBridgeService,
                rankGuessGameService,
                executors.commandTasks(),
                BotStat::incrementCommands,
                bytes -> {
                    try {
                        return cos.uploadImage(bytes);
                    } catch (Exception e) {
                        LOG.error("Error uploading image", e);
                        return null;
                    }
                },
                self::get,
                agentHandler,
                interactionHandler,
                bindService,
                mcMessageService,
                group -> QQApi.getGroupBotState(tokenManager.getToken(), group)
        );
    }

    private String getAvatar(String openId) {
        return QQApi.getAvatarUrl(runtimeConfig.current().qq().appId(), openId);
    }

    public void start() {
        if (closed.get()) {
            throw new IllegalStateException("QQBot has already been closed");
        }
        if (!running.compareAndSet(false, true)) {
            return;
        }
        runnerThread = Thread.currentThread();
        tokenManager.start();
        watchService.start();
        challengeService.start();
        mpWatchService.start();
//        discordBridgeService.start();
        LOG.info("Starting bot connection loop...");

        while (running.get()) {
            try {
                tokenManager.blockUntilValid();
                if (!running.get()) {
                    break;
                }

                LOG.info("Getting wss endpoint");
                String wssEndpoint = QQApi.getWSSEndpoint(tokenManager.getToken());
                LOG.info("Endpoint: {}", wssEndpoint);

                self.set(QQApi.getSelf(tokenManager.getToken()));

                LOG.info("Self info: id={}, nickname={}", self.get().id(), self.get().username());

                WSClient client = new WSClient(
                        URI.create(wssEndpoint),
                        startupConfig,
                        tokenManager::getToken,
                        router,
                        attachmentHandler,
                        discordBridgeService,
                        executors.gatewayEvents(),
                        interactionHandler
                );
                activeClient.set(client);

                CountDownLatch disconnectLatch = new CountDownLatch(1);
                client.setOnCloseCallback(disconnectLatch::countDown);

                try {
                    if (!client.connectBlocking()) {
                        throw new IllegalStateException("Gateway connection attempt failed");
                    }
                    LOG.info("Gateway session started");
                } catch (InterruptedException e) {
                    LOG.error("Connection interrupted", e);
                    Thread.currentThread().interrupt();
                    break;
                }

                try {
                    disconnectLatch.await();
                    LOG.warn("Gateway session closed. Preparing to reconnect...");
                } catch (InterruptedException e) {
                    LOG.warn("Bot interrupted while waiting for disconnect.");
                    Thread.currentThread().interrupt();
                    break;
                }
            } catch (Exception e) {
                if (running.get()) {
                    LOG.error("Gateway loop failed", e);
                }
            } finally {
                activeClient.set(null);
            }

            if (!running.get()) {
                break;
            }
            try {
                //noinspection BusyWait
                Thread.sleep(3000);
            } catch (InterruptedException e) {
                LOG.info("Bot interrupted. Shutting down connection loop.");
                Thread.currentThread().interrupt();
                break;
            }
        }
        runnerThread = null;
        running.set(false);
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        stop();
        rankGuessGameService.saveWeights();
        cos.close();
    }

    public void stop() {
        running.set(false);
        WSClient client = activeClient.getAndSet(null);
        if (client != null) {
            client.close();
        }
        Thread thread = runnerThread;
        if (thread != null && thread != Thread.currentThread()) {
            thread.interrupt();
        }
        agentHandler.close();
        watchService.close();
        challengeService.close();
        mpWatchService.close();
        discordBridgeService.close();
        tokenManager.close();
    }

    @Override
    public RuntimeStatus status() {
        WSClient client = activeClient.get();
        ScoreWatchService.Status watchStatus = watchService.status();
        return new RuntimeStatus(
                running.get() && !closed.get(),
                client != null && client.isOpen(),
                tokenManager.isValid(),
                watchStatus.running(),
                watchStatus.groupCount(),
                watchStatus.taskCount(),
                watchStatus.pollInterval()
        );
    }

    @Override
    public boolean reconnectGateway() {
        if (!running.get() || closed.get()) {
            return false;
        }
        WSClient client = activeClient.get();
        if (client == null) {
            return false;
        }
        client.close();
        return true;
    }

    @Override
    public boolean requestWatchPoll() {
        return watchService.requestPoll();
    }

    @Override
    public List<GroupWatches> listWatches() {
        return watchService.listAll().entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .map(entry -> new GroupWatches(entry.getKey(), entry.getValue()))
                .toList();
    }

    @Override
    public List<WatchView> listWatches(String groupId) {
        return watchService.list(groupId);
    }

    @Override
    public WatchView removeWatch(String groupId, long osuUserId) {
        return watchService.remove(groupId, osuUserId);
    }

    @Override
    public int clearWatches(String groupId) {
        return watchService.removeAll(groupId);
    }

    @Override
    public CacheControlResult controlCache(String operation, String type, long id) {
        return cacheControlClient.control(operation, type, id);
    }

    @Override
    public void requestStop() {
        shutdownRequest.run();
    }

    private void prepareStop() {
        // Snapshot before stopAll removes the active games.
        var rankGuessGroups = rankGuessGameService.activeGroupIds();
        rankGuessGameService.stopAll();

        RealtimeServiceInterruptionNotifier.NotificationResult result = interruptionNotifier.notifyGroups(
                watchService.activeTransientGroupIds(),
                rankGuessGroups,
                mpWatchService.activeGroupIds(),
                agentHandler.activeGroupIds()
        );
        if (result.failedGroups() == 0) {
            LOG.info("Sent restart interruption notices to {} affected groups", result.sentGroups());
        } else {
            LOG.warn(
                    "Sent restart interruption notices to {}/{} affected groups",
                    result.sentGroups(), result.targetGroups()
            );
        }
    }

    @Override
    public ConsoleCommandProcessor.ConsoleResult listPanels(String scope) {
        try {
            final List<PanelRecord> panelRecords = QQApi.listPanels(tokenManager.getToken(), scope);

            StringBuilder sb = new StringBuilder();

            sb.append("=== List of panels ===\n");
            sb.append("panel_id \t\t | scope \t | version \t\t | remark \n");
            for (PanelRecord record : panelRecords) {
                sb.append(record.panelId()).append("\t\t | ")
                        .append(record.scope()).append("\t | ")
                        .append(record.version()).append("\t\t | ")
                        .append(record.panel().remark()).append("\n");
            }
            return ConsoleCommandProcessor.ConsoleResult.success(sb.toString());
        } catch (Exception e) {
            return ConsoleCommandProcessor.ConsoleResult.failure("Error listing panels: " + e.getMessage());
        }
    }

    @Override
    public ConsoleCommandProcessor.ConsoleResult getPanel(String panelId) {
        try {
            final var panelRecord = QQApi.getPanel(tokenManager.getToken(), panelId);

            StringBuilder sb = new StringBuilder();

            sb.append("=== Panel info ===\n");
            sb.append("panel_id: ").append(panelId).append("\n");
            sb.append("scope: ").append(panelRecord.scope()).append("\n");
            sb.append("version: ").append(panelRecord.version()).append("\n");
            sb.append("updated_at: ").append(panelRecord.updatedAt()).append("\n");
            sb.append("created_at: ").append(panelRecord.createdAt()).append("\n");
            final Panel panel = panelRecord.panel();
            sb.append("panel: ").append("\n");
            sb.append("   version: ").append(panel.version()).append("\n");
            sb.append("   remark: ").append(panel.remark()).append("\n");
            final List<PanelItem> items = panel.items();
            sb.append("   items: ").append("\n");
            for (PanelItem item : items) {
                sb.append("      - name: ").append(item.name()).append("\n");
                sb.append("        desc: ").append(item.desc()).append("\n");
                sb.append("        type: ").append(item.type()).append("\n");
                sb.append("        only_admin: ").append(item.onlyAdmin()).append("\n");
                sb.append("        link: ").append(item.link()).append("\n");
            }

            sb.append("=== End of panel info ===");
            return ConsoleCommandProcessor.ConsoleResult.success(sb.toString());
        } catch (Exception e) {
            return ConsoleCommandProcessor.ConsoleResult.failure("Error getting panel: " + e.getMessage());
        }
    }

    @Override
    public ConsoleCommandProcessor.ConsoleResult createPanel(String scope, String jsonPath) {
        try {
            final String s = Files.readString(Path.of(jsonPath));

            final Panel panel = new Gson().fromJson(s, Panel.class);

            final String panelId = QQApi.createPanel(tokenManager.getToken(), scope, panel);

            return ConsoleCommandProcessor.ConsoleResult.success("Panel created with ID: " + panelId);
        } catch (Exception e) {
            return ConsoleCommandProcessor.ConsoleResult.failure("Error creating panel: " + e.getMessage());
        }
    }

    @Override
    public ConsoleCommandProcessor.ConsoleResult deletePanel(String panelId) {
        try {
            QQApi.deletePanel(tokenManager.getToken(), panelId);
            return ConsoleCommandProcessor.ConsoleResult.success("Panel deleted with ID: " + panelId);
        } catch (Exception e) {
            return ConsoleCommandProcessor.ConsoleResult.failure("Error deleting panel: " + e.getMessage());
        }
    }

    @Override
    public ConsoleCommandProcessor.ConsoleResult editPanel(String panelId, String jsonPath) {
        try {
            final String s = Files.readString(Path.of(jsonPath));

            final Panel panel = new Gson().fromJson(s, Panel.class);

            final int version = QQApi.editPanel(tokenManager.getToken(), panelId, panel);

            return ConsoleCommandProcessor.ConsoleResult.success("Panel edited with ID: " + panelId + ", version: " + version);
        } catch (Exception e) {
            return ConsoleCommandProcessor.ConsoleResult.failure("Error editing panel: " + e.getMessage());
        }
    }

    @Override
    public ConsoleCommandProcessor.ConsoleResult getGroupInfo(String groupId) {
        try {
            final GroupInfo groupInfo = QQApi.getGroupInfo(tokenManager.getToken(), groupId);

            String sb = "=== Group info ===\n" +
                    "group_id: " + groupId + "\n" +
                    "group_name: " + groupInfo.groupName() + "\n" +
                    "group_finger_memo: " + groupInfo.groupFingerMemo() + "\n" +
                    "group_class_text: " + groupInfo.groupClassText() + "\n" +
                    "group_tags: " + String.join(", ", groupInfo.groupTags()) + "\n" +
                    "group_member_num: " + groupInfo.groupMemberNum() + "\n" +
                    "==================";

            return ConsoleCommandProcessor.ConsoleResult.success(sb);
        } catch (Exception e) {
            return ConsoleCommandProcessor.ConsoleResult.failure("Error getting group info: " + e.getMessage());
        }
    }

    @Override
    public ConsoleCommandProcessor.ConsoleResult getGroupBotState(String groupId) {
        try {
            final GroupBotState groupBotState = QQApi.getGroupBotState(tokenManager.getToken(), groupId);

            String sb = "=== Group bot state ===\n" +
                    "group_id: " + groupId + "\n" +
                    "member_openid: " + groupBotState.memberOpenId() + "\n" +
                    "joined_at: " + groupBotState.joinedAt() + "\n" +
                    "allow_proactive_msg: " + groupBotState.allowProactiveMsg() + "\n" +
                    "recv_msg_setting: " + groupBotState.receiveMsgSetting() + "\n" +
                    "member_role: " + groupBotState.memberRole() + "\n" +
                    "=======================";

            return ConsoleCommandProcessor.ConsoleResult.success(sb);
        } catch (Exception e) {
            return ConsoleCommandProcessor.ConsoleResult.failure("Error getting group bot state: " + e.getMessage());
        }
    }
}
