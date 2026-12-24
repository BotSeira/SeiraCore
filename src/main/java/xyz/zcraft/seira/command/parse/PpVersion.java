package xyz.zcraft.seira.command.parse;

import xyz.zcraft.seira.api.OstellaApi.PpCalculator;
import xyz.zcraft.seira.command.ResolutionException;

import java.util.Comparator;
import java.util.List;

public record PpVersion(String base, String target) {
    public static String trailingSelector(String[] args) {
        if (args.length == 0) return null;
        String last = args[args.length - 1];
        return last.startsWith("#") || last.startsWith("$") ? last : null;
    }

    public static PpVersion resolve(String selector, List<PpCalculator> calculators) {
        if (calculators.isEmpty()) throw new ResolutionException("当前没有可用的 PP 计算器喵。");
        if (selector == null) {
            var latest = calculators.stream().max(Comparator.comparingInt(PpCalculator::id)).orElseThrow();
            return new PpVersion(null, latest.name());
        }
        int separator = selector.indexOf("...");
        if (separator < 0) return new PpVersion(null, find(selector, calculators).name());

        var base = find(selector.substring(0, separator), calculators);
        var target = find(selector.substring(separator + 3), calculators);
        if (base.id() >= target.id()) {
            throw new ResolutionException("对比版本 A...B 中，A 的 ID 必须小于 B 的 ID喵。");
        }
        return new PpVersion(base.name(), target.name());
    }

    private static PpCalculator find(String value, List<PpCalculator> calculators) {
        boolean byId = value.matches("#[0-9]+");
        if (!byId && !value.matches("[$][0-9a-fA-F]{1,40}")) {
            throw new ResolutionException("版本格式无效，请使用 /ppcalc 查询喵。\n> 可用格式：#ID / $Commit前缀 / A...B");
        }
        String key = value.substring(1);
        var matches = calculators.stream().filter(p -> byId
                ? Integer.toString(p.id()).equals(key)
                : p.commit().regionMatches(true, 0, key, 0, key.length())).toList();
        if (matches.isEmpty()) throw new ResolutionException("未找到计算器 " + value + "，请用 /ppcalc 查询喵。");
        if (matches.size() > 1) throw new ResolutionException("匹配到多个计算器，请使用更长的 Commit 前缀或 #ID喵。");
        return matches.getFirst();
    }

    public String label() {
        return base == null ? target : base + " → " + target;
    }
}
