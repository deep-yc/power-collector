package io.github.deepyc.power.ems;

/** 一次策略决策。reason 是给人看的，也是面试时最能讲清"为什么这会儿要充电"的东西。 */
public record Decision(
        long ts,
        String strategy,
        String slot,
        double price,
        int targetP,
        String action,
        String reason,
        double soc,
        int gridP,
        int loadP) {
}
