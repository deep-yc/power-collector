package io.github.deepyc.power.domain;

/** 质量码三档：GOOD 可信 / STALE 过期但最后有效 / BAD 不可信。 */
public final class Quality {
    public static final int GOOD = 0;
    public static final int STALE = 1;
    public static final int BAD = 2;

    private Quality() {
    }

    public static String name(int q) {
        return switch (q) {
            case GOOD -> "GOOD";
            case STALE -> "STALE";
            case BAD -> "BAD";
            default -> "UNKNOWN";
        };
    }
}
