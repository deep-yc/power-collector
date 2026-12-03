package io.github.deepyc.power.domain;

/**
 * 点表。qty 语义固定为"寄存器个数"（f32 占 2 个）；位类型时为"位数"。
 */
public record Point(
        String code,
        String type,
        int func,
        int addr,
        String rawType,
        int qty,
        double scale,
        double offset,
        Double deadband,
        String unit) {
}
