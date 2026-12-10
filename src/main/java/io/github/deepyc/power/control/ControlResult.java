package io.github.deepyc.power.control;

/** 一次下发的结局。stage 用于审计，不是给用户看的成功/失败两态。 */
public record ControlResult(
        boolean ok,
        String stage,
        int targetP,
        int actualP,
        String message,
        long costMs) {

    public static ControlResult idle() {
        return new ControlResult(true, "IDLE", 0, 0, "尚未下发", 0);
    }

    public static ControlResult rejected(int targetP, String why) {
        return new ControlResult(false, "REJECTED", targetP, 0, why, 0);
    }
}
