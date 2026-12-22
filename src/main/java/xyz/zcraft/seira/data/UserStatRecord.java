package xyz.zcraft.seira.data;

import java.time.LocalDate;

public record UserStatRecord(
        long userId,
        double pp,
        long globalRank,
        double accuracy,
        long playCount,
        long playTime,
        long rankedScore,
        long totalScore,
        long totalHits,
        int recordedAt,
        long updatedAt
) {
    public static int getDateInt(LocalDate date) {
        return date.getYear() * 10000 + date.getMonthValue() * 100 + date.getDayOfMonth();
    }
}
