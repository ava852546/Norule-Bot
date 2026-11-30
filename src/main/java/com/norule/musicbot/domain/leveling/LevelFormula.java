package com.norule.musicbot.domain.leveling;

public record LevelFormula(int quadratic, int linear, int base, int maximumLevel) {
    public static final LevelFormula DEFAULT = new LevelFormula(5, 50, 100, 100);

    public LevelFormula {
        if (quadratic < 0 || quadratic > 10_000 || linear < 0 || linear > 10_000
                || base < 1 || base > 100_000 || maximumLevel < 1 || maximumLevel > 1_000) {
            throw new IllegalArgumentException("Invalid level formula");
        }
    }

    public long threshold(int level) {
        if (level < 0 || level > maximumLevel) {
            throw new IllegalArgumentException("Level outside formula range");
        }
        long n = level;
        long sum = n * (n - 1) / 2;
        long squares = n * (n - 1) * (2 * n - 1) / 6;
        return quadratic * squares + linear * sum + base * n;
    }

    public int levelFor(long totalXp) {
        int lower = 0;
        int upper = maximumLevel;
        while (lower < upper) {
            int middle = (lower + upper + 1) / 2;
            if (threshold(middle) <= totalXp) {
                lower = middle;
            } else {
                upper = middle - 1;
            }
        }
        return lower;
    }
}
