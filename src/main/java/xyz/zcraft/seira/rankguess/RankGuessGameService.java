package xyz.zcraft.seira.rankguess;

import com.google.gson.JsonObject;
import org.jetbrains.annotations.NotNull;
import xyz.zcraft.seira.bot.data.msg.MessageReference;
import xyz.zcraft.seira.db.RankGuessRecordStore;
import xyz.zcraft.seira.rankguess.data.*;

import java.time.Clock;
import java.time.Duration;
import java.util.*;
import java.util.function.Consumer;
import java.util.regex.Pattern;

import static xyz.zcraft.seira.rankguess.RankGuessGame.COPY_PUNISHMENT_THRESHOLD;

public final class RankGuessGameService {
    public static final int SCORING_VERSION = 1;
    public static final int MIN_GAMES_TO_RANK = 5;
    private static final Duration END_PROTECTION_DURATION = Duration.ofMinutes(3);
    private static final int MIN_PARTICIPANT_TO_RECORD = 3;
    private static final Pattern SUFFIX_NUMBER_PATTERN = Pattern.compile("^[A-Za-z\\-_ ]+\\d+$");
    private static final Pattern PREFIX_NUMBER_PATTERN = Pattern.compile("^\\d+[A-Za-z\\-_ ]+$");
    private final Map<String, RankGuessGame> games = new HashMap<>();
    private final RankGuessWeights weights;
    private final Clock clock;
    private final Consumer<FinishedRound> recordWriter;

    public RankGuessGameService() {
        this.clock = Clock.systemUTC();
        this.weights = new RankGuessWeights();
        this.recordWriter = RankGuessRecordStore::save;
    }

    static double logarithmicError(long guess, long actualRank) {
        return Math.abs(Math.log10(guess) - Math.log10(actualRank));
    }

    @NotNull
    public static String getGlobalRankRange(long l) {
        if (l <= 10_000) {
            return "#1 - #10k";
        } else if (l <= 50_000) {
            return "#10k - #50k";
        } else if (l <= 200_000) {
            return "#50k - #200k";
        } else if (l <= 500_000) {
            return "#200k - #500k";
        } else {
            return ">#500k";
        }
    }

    @NotNull
    public static String getPPRange(double pp) {
        if (pp <= 80) {
            return "<80pp";
        } else if (pp <= 150) {
            return "80pp - 150pp";
        } else if (pp <= 250) {
            return "150pp - 250pp";
        } else if (pp <= 350) {
            return "250pp - 350pp";
        } else if (pp <= 500) {
            return "350pp - 500pp";
        } else {
            return ">500pp";
        }
    }

    public static boolean isOutstandingGuess(
            long guess, long actualRank, int participants, int revealedHints, int totalHints
    ) {
        double allowedDifference = 50.0 * Math.pow(actualRank / 1000.0, 0.65);

        double participantFactor = 1.0 - Math.min(0.15, Math.max(0, participants - 3) * 0.02);

        double progress = totalHints <= 0 ? 0.0
                : Math.clamp(revealedHints / (double) totalHints, 0.0, 1.0);

        double hintFactor = 1.0 - 0.10 * progress;

        allowedDifference *= participantFactor * hintFactor;

        return Math.abs(guess - actualRank) <= allowedDifference;
    }

    public static List<Map.Entry<String, Double>> getUsernameFeature(String username) {
        if (username == null || username.isBlank()) {
            return List.of();
        }

        final List<Map.Entry<String, Double>> features = new ArrayList<>();

        final int leftBracket = username.indexOf("[");
        final int rightBracket = username.indexOf("]");
        if (username.contains("[") && username.contains("]") && leftBracket < rightBracket) {
//            if (leftBracket == 0 && rightBracket == username.length() - 1) {
//                // [Example]
//                features.add("被[]包裹");
//            }

            if (leftBracket == 0 && rightBracket < username.length() - 1) {
                // [Prefix]Example
                final String prefix = username.substring(0, rightBracket + 1);
                features.add(Map.entry("有前缀 `" + prefix + "`", 0.5));
            }
        }

        if (username.charAt(0) == username.charAt(username.length() - 1)) {
            features.add(Map.entry("为 `首尾一样`", 0.4));
        }


        boolean hasLetter = username.chars().anyMatch(Character::isLetter);
        if (hasLetter) {
            if (Objects.equals(username, username.toUpperCase())) {
                features.add(Map.entry("为 `全大写`", 0.2));
            } else if (Objects.equals(username, username.toLowerCase())) {
                features.add(Map.entry("为 `全小写`", 0.2));
            }
        }

        features.add(Map.entry("长度为 `" + username.length() + "`", 0.1));

        if (username.contains(" ")) {
            features.add(Map.entry("有 `空格`", 0.15));
        }

        if (username.contains("_")) {
            features.add(Map.entry("有 `下划线(_)`", 0.15));
        }

        if (username.contains("-")) {
            features.add(Map.entry("有 `横杠(-)`", 0.15));
        }

        if (PREFIX_NUMBER_PATTERN.matcher(username).matches()) {
            features.add(Map.entry("是 `一串数字一串字母`", 0.25));
        } else if (SUFFIX_NUMBER_PATTERN.matcher(username).matches()) {
            features.add(Map.entry("是 `一串字母一串数字`", 0.25));
        }

        return features;
    }

    public void saveWeights() {
        weights.saveToFile();
    }

    public JsonObject generateWeights(String groupId) {
        return weights.generateWeights(groupId);
    }

    public synchronized Reservation reserve(String groupId, String starterUserId, boolean fromGroup) {
        if (games.containsKey(groupId)) {
            return null;
        }

        Reservation reservation = new Reservation(groupId, UUID.randomUUID());
        games.put(groupId, new RankGuessGame(reservation.token(), starterUserId, fromGroup));
        return reservation;
    }

    public synchronized RankGuessGame activate(Reservation reservation, Round round, MessageReference videoRef) {
        if (round == null) {
            throw new IllegalArgumentException("Round must not be null");
        }
        RankGuessGame game = games.get(reservation.groupId());
        if (game == null || !game.token.equals(reservation.token())) {
            return null;
        }

        game.round = round;
        game.videoRef = videoRef;
        game.guessingStartedAt = clock.instant();

        return game;
    }

    public synchronized void cancel(Reservation reservation) {
        RankGuessGame game = games.get(reservation.groupId());
        if (game != null && game.token.equals(reservation.token())) {
            games.remove(reservation.groupId());
        }
    }

    public synchronized Set<String> activeGroupIds() {
        return Set.copyOf(games.keySet());
    }

    public synchronized GuessResponse guess(String groupId, String senderUserId, long guess) {
        if (guess <= 0) {
            throw new IllegalArgumentException("Rank must be positive");
        }

        RankGuessGame game = games.get(groupId);
        if (game == null) {
            return GuessResponse.ofStatus(GuessStatus.NO_GAME);
        }
        if (game.round == null) {
            return GuessResponse.ofStatus(GuessStatus.STARTING);
        }

        final Guess previousGuess = game.guesses.get(senderUserId);

        if (previousGuess != null) {
            final long l = (System.currentTimeMillis() - previousGuess.timestamp()) / 1000;

            if (l < 20) {
                return GuessResponse.ofStatus(GuessStatus.TOO_SOON);
            }
        }

        final int guessNumber = game.guessCount.incrementAndGet();

        LinkedList<ScoreMultiplier> multipliers = new LinkedList<>();

        for (RankGuessGame.Hint hint : game.getRevealedHints()) {
            multipliers.add(new ScoreMultiplier.HintMultiplier(hint));
        }

        if (guessNumber == 1) {
            multipliers.add(new ScoreMultiplier.FirstGuessMultiplier());
        } else {
            multipliers.add(new ScoreMultiplier.OrderMultiplier(guessNumber));
        }

        String message = null;

        List<Guess> otherGuesses = game.guesses.entrySet().stream()
                .filter(entry -> !Objects.equals(entry.getKey(), senderUserId))
                .map(Map.Entry::getValue)
                .toList();

        long closestGuess = otherGuesses.stream()
                .mapToLong(Guess::rank)
                .boxed()
                .min(Comparator.comparingLong(previous -> Math.abs(previous - guess)))
                .orElse(-1L);

        if (closestGuess != -1) {
            double absoluteDifference = Math.abs(closestGuess - guess);
            double relativeDifference = absoluteDifference / (double) Math.max(closestGuess, guess);

            boolean copied =
                    (absoluteDifference <= 100 && relativeDifference <= 0.01)
                            || Math.abs(Math.log10(closestGuess) - Math.log10(guess)) < 0.005;

            if (copied) {
                multipliers.add(new ScoreMultiplier.CopyPunishmentMultiplier());
            }
        }

        game.guesses.put(senderUserId, Guess.of(guess, game.nextSequence++, multipliers));

        final int i = game.guesses.size();

        if (i >= COPY_PUNISHMENT_THRESHOLD && !game.copyPunishmentReduced) {
            game.copyPunishmentReduced = true;
            message = "提示：由于本次游戏参与人数较多，所有猜测的抄袭惩罚已降至 `-2.5%` ~";
        }

        final GuessResult guessResult = new GuessResult(
                previousGuess == null ? GuessStatus.RECORDED : GuessStatus.UPDATED,
                guess,
                multipliers,
                game.getMultipliersString(multipliers),
                game.guesses.size()
        );

        return GuessResponse.of(game, guessResult, message);
    }

    public synchronized EndResult end(
            String groupId, String senderUserId, boolean admin, boolean force
    ) {
        RankGuessGame game = games.get(groupId);
        if (game == null) {
            return new EndResult(EndResult.EndStatus.NO_GAME, null, null);
        }
        if (game.round == null) {
            return new EndResult(EndResult.EndStatus.STARTING, null, null);
        }
        if (!force
                && clock.instant().isBefore(game.guessingStartedAt.plus(END_PROTECTION_DURATION))
                && !Objects.equals(game.starterUserId, senderUserId)
                && !admin) {
            return new EndResult(EndResult.EndStatus.FORBIDDEN, null, null);
        }

        List<Standing> standings = new ArrayList<>(game.guesses.size());
        for (Map.Entry<String, Guess> entry : game.guesses.entrySet()) {
            Guess guess = entry.getValue();

            double error = logarithmicError(guess.rank(), game.round.actualRank());
            double accuracy = Math.max(0, 1 - error);

            double pointsRaw = 1000 * Math.pow(accuracy, 1.10);

            double finalMultiplier = 1;
            for (ScoreMultiplier multiplier : guess.multipliers()) {
                finalMultiplier += game.getMultiplierDelta(multiplier);
            }

            standings.add(new Standing(
                    entry.getKey(),
                    guess.rank(),
                    pointsRaw,
                    finalMultiplier,
                    pointsRaw * finalMultiplier,
                    game.round.actualRank() - guess.rank(),
                    error,
                    guess.sequence()
            ));
        }
        standings.sort(Comparator
                .comparingDouble(Standing::points).reversed()
                .thenComparingDouble(Standing::error)
                .thenComparingLong(Standing::sequence));

        FinishedRound finished = new FinishedRound(
                game.token, groupId, game.fromGroup, game.guessingStartedAt, clock.instant(),
                SCORING_VERSION, game.round, standings, game.starterUserId
        );

        EndResult.RankType rankType = EndResult.RankType.RANKED;

        if (game.guesses.size() < MIN_PARTICIPANT_TO_RECORD) {
            rankType = EndResult.RankType.NOT_ENOUGH_PARTICIPANT;
        }

        if (!game.round.standard()) {
            rankType = EndResult.RankType.NOT_A_STANDARD_GAME;
        }

        recordWriter.accept(finished);
        weights.recordRound(groupId, game.round.userId(), game.round.scoreId());

        games.remove(groupId);
        game.markEnded();

        return new EndResult(
                EndResult.EndStatus.FINISHED,
                finished,
                rankType
        );
    }

    public WishResult wish(String groupId, Long boundUid) {
        return weights.tryWish(groupId, boundUid);
    }

    public WishResult wishScore(String groupId, Long scoreId) {
        return weights.tryWishScore(groupId, scoreId);
    }

    public void stopAll() {
        Map<String, RankGuessGame> snapshot;
        synchronized (this) {
            snapshot = Map.copyOf(games);
        }
        snapshot.forEach((s, g) -> {
            if (g.isEnded()) return;

            end(s, null, true, true);
        });
    }

    public synchronized GameStatus getStatus(String s) {
        final RankGuessGame rankGuessGame = games.get(s);
        if (rankGuessGame == null) {
            return GameStatus.NO_GAME;
        }
        if (rankGuessGame.getRound() == null) {
            return GameStatus.STARTING;
        }
        return GameStatus.RUNNING;
    }

    public synchronized MessageReference getVideoMessageRef(String s) {
        final RankGuessGame rankGuessGame = games.get(s);
        if (rankGuessGame == null || rankGuessGame.getRound() == null || rankGuessGame.getVideoRef() == null) {
            return null;
        }

        return rankGuessGame.getVideoRef();
    }

    public synchronized int getParticipantCount(String groupId) {
        final RankGuessGame rankGuessGame = games.get(groupId);
        if (rankGuessGame == null) {
            return 0;
        }
        return rankGuessGame.guesses.size();
    }

    public synchronized Map<String, Guess> getGuessesSnapshot(String groupId) {
        final RankGuessGame rankGuessGame = games.get(groupId);
        if (rankGuessGame == null) {
            return Map.of();
        }
        return Map.copyOf(rankGuessGame.guesses);
    }

    public RankGuessWeights.Probability getProbabilityFor(String groupId, Long boundUid) {
        return weights.getProbability(groupId, boundUid);
    }

    public enum GameStatus {
        NO_GAME,
        STARTING,
        RUNNING
    }

    public enum GuessStatus {
        NO_GAME,
        STARTING,
        RECORDED,
        TOO_SOON,
        UPDATED
    }

    public enum WishResult {
        SUCCESS,
        ALREADY_WISHED,
        RECENTLY_PICKED
    }
}
