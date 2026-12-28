package xyz.zcraft.seira.watch;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

public final class ScoreWatchService implements AutoCloseable {
    private static final Logger LOG = LogManager.getLogger(ScoreWatchService.class);
    private static final int BATCH_SCORE_LIMIT = 20;

    private final Object lock = new Object();
    private final Map<String, Map<Long, WatchEntry>> watchesByGroup = new LinkedHashMap<>();
    private final Map<String, SpecificWatchEntry> specificWatchesByGroup = new LinkedHashMap<>();
    private final ScoreWatchApi api;
    private final WatchScoreNotifier notifier;
    private final SpecificScoreNotifier specificNotifier;
    private final SpecificScoreWatchStore specificWatchStore;
    private final Duration pollInterval;
    private final Clock clock;
    private final ScheduledExecutorService scheduler;
    private final AtomicBoolean started = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final List<RecentScoreListener> listeners = new java.util.concurrent.CopyOnWriteArrayList<>();

    public ScoreWatchService(
            ScoreWatchApi api,
            WatchScoreNotifier notifier,
            SpecificScoreNotifier specificNotifier,
            SpecificScoreWatchStore specificWatchStore,
            Duration pollInterval
    ) {
        this(api, notifier, specificNotifier, specificWatchStore, pollInterval, Clock.systemUTC());
    }

    ScoreWatchService(
            ScoreWatchApi api,
            WatchScoreNotifier notifier,
            SpecificScoreNotifier specificNotifier,
            SpecificScoreWatchStore specificWatchStore,
            Duration pollInterval,
            Clock clock
    ) {
        this.api = Objects.requireNonNull(api);
        this.notifier = Objects.requireNonNull(notifier);
        this.specificNotifier = Objects.requireNonNull(specificNotifier);
        this.specificWatchStore = Objects.requireNonNull(specificWatchStore);
        this.pollInterval = requirePositive(pollInterval, "pollInterval");
        this.clock = Objects.requireNonNull(clock);
        for (SpecificScoreWatchState state : specificWatchStore.loadAll()) {
            specificWatchesByGroup.put(state.groupId(), new SpecificWatchEntry(state));
        }
        this.scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "seira-score-watch");
            thread.setDaemon(true);
            return thread;
        });
    }

    private static List<RecentScore> scoresAfter(List<RecentScore> scores, Long lastScoreId) {
        if (scores.isEmpty()) {
            return List.of();
        }
        if (lastScoreId == null) {
            return List.copyOf(scores);
        }
        for (int index = 0; index < scores.size(); index++) {
            if (scores.get(index).scoreId() == lastScoreId) {
                return List.copyOf(scores.subList(0, index));
            }
        }
        return List.copyOf(scores);
    }

    private static WatchView view(WatchEntry entry, Instant now) {
        Duration remaining = Duration.between(now, entry.expiresAt);
        return new WatchView(entry.target, remaining.isNegative() ? Duration.ZERO : remaining);
    }

    private static Duration requirePositive(Duration duration, String name) {
        if (duration == null || duration.isZero() || duration.isNegative()) {
            throw new IllegalArgumentException(name + " must be positive");
        }
        return duration;
    }

    private static Set<Long> requirePositiveIds(Set<Long> ids, String name) {
        if (ids == null || ids.isEmpty()) {
            throw new IllegalArgumentException(name + " must not be empty");
        }
        LinkedHashSet<Long> result = new LinkedHashSet<>();
        for (Long id : ids) {
            if (id == null || id <= 0) {
                throw new IllegalArgumentException(name + " must contain only positive IDs");
            }
            result.add(id);
        }
        return Set.copyOf(result);
    }

    public void addListener(RecentScoreListener listener) {
        listeners.add(Objects.requireNonNull(listener));
    }

    public void start() {
        if (closed.get()) {
            throw new IllegalStateException("Score watch service has been closed");
        }
        if (!started.compareAndSet(false, true)) {
            return;
        }
        scheduler.scheduleWithFixedDelay(
                this::pollSafely,
                pollInterval.toMillis(),
                pollInterval.toMillis(),
                TimeUnit.MILLISECONDS
        );
    }

    public WatchView add(String groupId, WatchTarget target, Duration duration) {
        Objects.requireNonNull(groupId);
        Objects.requireNonNull(target);
        requirePositive(duration, "duration");

        Map<Long, List<RecentScore>> current = api.getRecentScores(List.of(target.userId()), 1);
        Long baselineScoreId = current.getOrDefault(target.userId(), List.of()).stream()
                .findFirst()
                .map(RecentScore::scoreId)
                .orElse(null);
        Instant expiresAt = clock.instant().plus(duration);
        WatchEntry entry = new WatchEntry(target, expiresAt, baselineScoreId);

        synchronized (lock) {
            removeExpiredLocked(clock.instant());
            watchesByGroup.computeIfAbsent(groupId, _ -> new LinkedHashMap<>())
                    .put(target.userId(), entry);
        }
        return view(entry, clock.instant());
    }

    public WatchView remove(String groupId, long userId) {
        synchronized (lock) {
            removeExpiredLocked(clock.instant());
            Map<Long, WatchEntry> groupWatches = watchesByGroup.get(groupId);
            if (groupWatches == null) {
                return null;
            }
            WatchEntry removed = groupWatches.remove(userId);
            if (groupWatches.isEmpty()) {
                watchesByGroup.remove(groupId);
            }
            return removed == null ? null : view(removed, clock.instant());
        }
    }

    public WatchView removeByQqOpenId(String groupId, String qqOpenId) {
        synchronized (lock) {
            removeExpiredLocked(clock.instant());
            Map<Long, WatchEntry> groupWatches = watchesByGroup.get(groupId);
            if (groupWatches == null) {
                return null;
            }
            WatchEntry found = groupWatches.values().stream()
                    .filter(entry -> entry.target.qqOpenId().equals(qqOpenId))
                    .findFirst()
                    .orElse(null);
            if (found == null) {
                return null;
            }
            groupWatches.remove(found.target.userId());
            if (groupWatches.isEmpty()) {
                watchesByGroup.remove(groupId);
            }
            return view(found, clock.instant());
        }
    }

    public int removeAll(String groupId) {
        synchronized (lock) {
            removeExpiredLocked(clock.instant());
            Map<Long, WatchEntry> removed = watchesByGroup.remove(groupId);
            return removed == null ? 0 : removed.size();
        }
    }

    public List<WatchView> list(String groupId) {
        Instant now = clock.instant();
        synchronized (lock) {
            removeExpiredLocked(now);
            Map<Long, WatchEntry> entries = watchesByGroup.get(groupId);
            if (entries == null) {
                return List.of();
            }
            return entries.values().stream()
                    .map(entry -> view(entry, now))
                    .sorted(Comparator.comparing(view -> view.target().username(), String.CASE_INSENSITIVE_ORDER))
                    .toList();
        }
    }

    public Map<String, List<WatchView>> listAll() {
        Instant now = clock.instant();
        synchronized (lock) {
            removeExpiredLocked(now);
            Map<String, List<WatchView>> result = new LinkedHashMap<>();
            watchesByGroup.forEach((groupId, entries) -> result.put(
                    groupId,
                    entries.values().stream()
                            .map(entry -> view(entry, now))
                            .sorted(Comparator.comparing(
                                    watch -> watch.target().username(),
                                    String.CASE_INSENSITIVE_ORDER
                            ))
                            .toList()
            ));
            return Map.copyOf(result);
        }
    }

    /**
     * Returns groups whose temporary score watches will be lost when this process stops.
     */
    public Set<String> activeTransientGroupIds() {
        synchronized (lock) {
            removeExpiredLocked(clock.instant());
            return Set.copyOf(watchesByGroup.keySet());
        }
    }

    public SpecificScoreWatchState startSpecific(
            String groupId,
            Set<Long> userIds,
            Set<Long> beatmapIds
    ) {
        Objects.requireNonNull(groupId);
        Set<Long> normalizedUserIds = requirePositiveIds(userIds, "userIds");
        Set<Long> normalizedBeatmapIds = requirePositiveIds(beatmapIds, "beatmapIds");

        Map<Long, List<RecentScore>> current = api.getRecentScores(normalizedUserIds, 1);
        Map<Long, Long> lastScoreIds = new LinkedHashMap<>();
        for (long userId : normalizedUserIds) {
            current.getOrDefault(userId, List.of()).stream()
                    .findFirst()
                    .map(RecentScore::scoreId)
                    .ifPresent(scoreId -> lastScoreIds.put(userId, scoreId));
        }

        synchronized (lock) {
            var state = new SpecificScoreWatchState(
                    groupId, normalizedUserIds, normalizedBeatmapIds, lastScoreIds, Instant.ofEpochMilli(clock.millis())
            );
            specificWatchStore.save(state);
            specificWatchesByGroup.put(groupId, new SpecificWatchEntry(state));
            return state;
        }
    }

    public boolean stopSpecific(String groupId) {
        Objects.requireNonNull(groupId);
        synchronized (lock) {
            SpecificWatchEntry entry = specificWatchesByGroup.get(groupId);
            if (entry == null || !entry.activeAt(clock.instant())) {
                return false;
            }
            specificWatchStore.delete(groupId);
            specificWatchesByGroup.remove(groupId);
            return true;
        }
    }

    public SpecificScoreWatchState specificState(String groupId) {
        synchronized (lock) {
            SpecificWatchEntry entry = specificWatchesByGroup.get(groupId);
            return entry == null || !entry.activeAt(clock.instant()) ? null : entry.snapshot(groupId);
        }
    }

    public Status status() {
        synchronized (lock) {
            removeExpiredLocked(clock.instant());
            int taskCount = watchesByGroup.values().stream().mapToInt(Map::size).sum();
            return new Status(started.get() && !closed.get(), watchesByGroup.size(), taskCount, pollInterval);
        }
    }

    public boolean requestPoll() {
        if (!started.get() || closed.get()) {
            return false;
        }
        try {
            scheduler.execute(this::pollSafely);
            return true;
        } catch (RejectedExecutionException ignored) {
            return false;
        }
    }

    public void pollNow() {
        expireSpecificWatches(clock.instant());
        Instant now = clock.instant();
        Map<Long, List<WatchRef>> watchesByUid = snapshotByUid(now);
        Map<Long, List<SpecificWatchRef>> specificWatchesByUid = snapshotSpecificByUid(now);
        Set<Long> watchedUserIds = new LinkedHashSet<>(watchesByUid.keySet());
        watchedUserIds.addAll(specificWatchesByUid.keySet());
        for (RecentScoreListener listener : listeners) watchedUserIds.addAll(listener.watchedUserIds());

        Map<Long, List<RecentScore>> recentScores = watchedUserIds.isEmpty() ? Map.of()
                : api.getRecentScores(watchedUserIds, BATCH_SCORE_LIMIT);
        Map<Long, byte[]> renderedScores = new HashMap<>();
        for (long userId : watchedUserIds) {
            List<RecentScore> scores = recentScores.getOrDefault(userId, List.of());
            for (WatchRef watch : watchesByUid.getOrDefault(userId, List.of())) {
                sendNewScores(watch, scores, renderedScores);
            }
            for (SpecificWatchRef watch : specificWatchesByUid.getOrDefault(userId, List.of())) {
                sendNewSpecificScores(watch, scores);
            }
        }
        for (RecentScoreListener listener : listeners) {
            try {
                listener.acceptRecentScores(recentScores);
            } catch (RuntimeException e) {
                LOG.error("Failed to process additional recent-score consumer", e);
            }
        }
    }

    private void sendNewScores(WatchRef watch, List<RecentScore> scores, Map<Long, byte[]> renderedScores) {
        List<RecentScore> newScores = scoresAfter(scores, watch.entry.lastScoreId);
        for (RecentScore score : newScores.reversed()) {
            if (!isCurrentAndActive(watch)) {
                return;
            }
            try {
                byte[] image = renderedScores.computeIfAbsent(
                        score.scoreId(),
                        _ -> api.renderScore(watch.entry.target.userId(), score.scoreId())
                );
                if (!notifier.sendScore(watch.groupId, score, image)) {
                    LOG.warn("Failed to send watched score {} to group {}", score.scoreId(), watch.groupId);
                    return;
                }
                markSent(watch, score.scoreId());
            } catch (RuntimeException e) {
                LOG.error("Failed to process watched score {} for group {}", score.scoreId(), watch.groupId, e);
                return;
            }
        }
    }

    private Map<Long, List<WatchRef>> snapshotByUid(Instant now) {
        synchronized (lock) {
            removeExpiredLocked(now);
            Map<Long, List<WatchRef>> result = new LinkedHashMap<>();
            watchesByGroup.forEach((groupId, groupWatches) -> groupWatches.forEach((uid, entry) ->
                    result.computeIfAbsent(uid, _ -> new ArrayList<>()).add(new WatchRef(groupId, entry))
            ));
            return result;
        }
    }

    private void expireSpecificWatches(Instant now) {
        List<Map.Entry<String, SpecificWatchEntry>> expired;
        synchronized (lock) {
            expired = specificWatchesByGroup.entrySet().stream()
                    .filter(entry -> !entry.getValue().activeAt(now))
                    .map(entry -> Map.entry(entry.getKey(), entry.getValue()))
                    .toList();
        }
        expired.forEach(item -> notifySpecificExpiration(item.getKey(), item.getValue()));
    }

    private void notifySpecificExpiration(String groupId, SpecificWatchEntry entry) {
        synchronized (lock) {
            if (specificWatchesByGroup.get(groupId) != entry || entry.notifyingExpiration) return;
            entry.notifyingExpiration = true;
        }

        try {
            if (!entry.expirationNotified && !specificNotifier.sendExpired(groupId, entry.userIds, entry.beatmapIds)) {
                LOG.warn("Failed to send specific watch expiration to group {}", groupId);
                return;
            }
            synchronized (lock) {
                entry.expirationNotified = true;
                if (specificWatchesByGroup.get(groupId) == entry) {
                    specificWatchStore.delete(groupId);
                    specificWatchesByGroup.remove(groupId);
                }
            }
        } catch (RuntimeException e) {
            LOG.error("Failed to process specific watch expiration for group {}", groupId, e);
        } finally {
            synchronized (lock) {
                entry.notifyingExpiration = false;
            }
        }
    }

    private Map<Long, List<SpecificWatchRef>> snapshotSpecificByUid(Instant now) {
        synchronized (lock) {
            Map<Long, List<SpecificWatchRef>> result = new LinkedHashMap<>();
            specificWatchesByGroup.forEach((groupId, entry) -> {
                if (!entry.activeAt(now)) return;
                entry.userIds.forEach(userId -> result.computeIfAbsent(userId, _ -> new ArrayList<>())
                        .add(new SpecificWatchRef(groupId, userId, entry)));
            });
            return result;
        }
    }

    private void sendNewSpecificScores(SpecificWatchRef watch, List<RecentScore> scores) {
        Long lastScoreId;
        synchronized (lock) {
            lastScoreId = watch.entry.lastScoreIds.get(watch.userId);
        }
        List<RecentScore> newScores = scoresAfter(scores, lastScoreId);
        for (RecentScore score : newScores.reversed()) {
            if (!isCurrentAndActive(watch)) {
                return;
            }
            try {
                if (watch.entry.beatmapIds.contains(score.beatmapId())
                        && !specificNotifier.sendScoreId(watch.groupId, score.scoreId())) {
                    LOG.warn("Failed to send specific watched score {} to group {}", score.scoreId(), watch.groupId);
                    return;
                }
                markSpecificSeen(watch, score.scoreId());
            } catch (RuntimeException e) {
                LOG.error(
                        "Failed to process specific watched score {} for group {}",
                        score.scoreId(), watch.groupId, e
                );
                return;
            }
        }
    }

    private boolean isCurrentAndActive(SpecificWatchRef watch) {
        synchronized (lock) {
            return specificWatchesByGroup.get(watch.groupId) == watch.entry && watch.entry.activeAt(clock.instant());
        }
    }

    private void markSpecificSeen(SpecificWatchRef watch, long scoreId) {
        synchronized (lock) {
            if (specificWatchesByGroup.get(watch.groupId) == watch.entry && watch.entry.activeAt(clock.instant())) {
                specificWatchStore.updateLastScoreId(watch.groupId, watch.userId, scoreId);
                watch.entry.lastScoreIds.put(watch.userId, scoreId);
            }
        }
    }

    private boolean isCurrentAndActive(WatchRef watch) {
        synchronized (lock) {
            WatchEntry current = watchesByGroup
                    .getOrDefault(watch.groupId, Map.of())
                    .get(watch.entry.target.userId());
            return current == watch.entry && current.expiresAt.isAfter(clock.instant());
        }
    }

    private void markSent(WatchRef watch, long scoreId) {
        synchronized (lock) {
            WatchEntry current = watchesByGroup
                    .getOrDefault(watch.groupId, Map.of())
                    .get(watch.entry.target.userId());
            if (current == watch.entry) {
                current.lastScoreId = scoreId;
            }
        }
    }

    private void pollSafely() {
        try {
            pollNow();
        } catch (RuntimeException e) {
            LOG.error("Failed to poll watched scores", e);
        }
    }

    private void removeExpiredLocked(Instant now) {
        Set<String> emptyGroups = new LinkedHashSet<>();
        watchesByGroup.forEach((groupId, groupWatches) -> {
            groupWatches.values().removeIf(entry -> !entry.expiresAt.isAfter(now));
            if (groupWatches.isEmpty()) {
                emptyGroups.add(groupId);
            }
        });
        emptyGroups.forEach(watchesByGroup::remove);
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            scheduler.shutdownNow();
        }
    }

    private static final class WatchEntry {
        private final WatchTarget target;
        private final Instant expiresAt;
        private volatile Long lastScoreId;

        private WatchEntry(WatchTarget target, Instant expiresAt, Long lastScoreId) {
            this.target = target;
            this.expiresAt = expiresAt;
            this.lastScoreId = lastScoreId;
        }
    }

    private record WatchRef(String groupId, WatchEntry entry) {
    }

    private static final class SpecificWatchEntry {
        private final Set<Long> userIds;
        private final Set<Long> beatmapIds;
        private final Map<Long, Long> lastScoreIds;
        private final Instant startedAt;
        private final Instant expiresAt;
        private boolean notifyingExpiration;
        private boolean expirationNotified;

        private SpecificWatchEntry(SpecificScoreWatchState state) {
            this.userIds = state.userIds();
            this.beatmapIds = state.beatmapIds();
            this.lastScoreIds = new LinkedHashMap<>(state.lastScoreIds());
            this.startedAt = state.startedAt();
            this.expiresAt = state.expiresAt();
        }

        private boolean activeAt(Instant now) {
            return expiresAt.isAfter(now);
        }

        private SpecificScoreWatchState snapshot(String groupId) {
            return new SpecificScoreWatchState(groupId, userIds, beatmapIds, lastScoreIds, startedAt);
        }
    }

    private record SpecificWatchRef(String groupId, long userId, SpecificWatchEntry entry) {
    }

    public record Status(boolean running, int groupCount, int taskCount, Duration pollInterval) {
    }
}
