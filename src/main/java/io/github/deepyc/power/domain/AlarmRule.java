package io.github.deepyc.power.domain;

/** 告警规则：GT 大于 / LT 小于 / OUT 超出区间。 */
public record AlarmRule(
        long id,
        String code,
        String op,
        double t1,
        Double t2,
        int durationMs,
        String level,
        String message) {
}
