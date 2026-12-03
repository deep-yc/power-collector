package io.github.deepyc.power.domain;

public record Alarm(
        long id,
        String code,
        long ruleId,
        String level,
        String message,
        String status,
        long startTs,
        Long endTs,
        double triggerVal,
        double peakVal) {
}
