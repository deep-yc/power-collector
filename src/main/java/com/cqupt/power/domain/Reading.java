package com.cqupt.power.domain;

public record Reading(
        String code,
        String type,
        long raw,
        double val,
        int quality,
        long ts) {
}
