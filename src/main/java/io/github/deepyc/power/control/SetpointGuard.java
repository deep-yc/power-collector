package io.github.deepyc.power.control;

import io.github.deepyc.power.domain.Quality;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 控制层护栏：策略可以"想"下发任何值，能不能真的发出去由这里决定。
 *
 * <p>四类约束，顺序就是如果同时命中时谁优先：
 * <ol>
 *   <li>链路/质量：数据不可信时一律不发（宁可不动，不能乱动）</li>
 *   <li>设备状态：故障字非零、SOC 到边界，直接拒绝</li>
 *   <li>能力边界：超出 PCS 额定功率 → 限幅到额定值，而不是拒绝</li>
 *   <li>变化率：一次最多变化 rampKw，避免功率阶跃冲击 PCS 和电池</li>
 * </ol>
 * 限幅和拒绝的区别要讲清楚：限幅是"能做，但只做这么多"；拒绝是"不能做"。
 */
@Component
public class SetpointGuard {

    private final int pMaxKw;
    private final int rampKw;
    private final double socLow;
    private final double socHigh;
    private final long minIntervalMs;
    private final int deadbandKw;

    public SetpointGuard(@Value("${ems.pmax-kw:250}") int pMaxKw,
                         @Value("${ems.ramp-kw:150}") int rampKw,
                         @Value("${ems.soc-low:12}") double socLow,
                         @Value("${ems.soc-high:95}") double socHigh,
                         @Value("${ems.min-interval-ms:900}") long minIntervalMs,
                         @Value("${ems.deadband-kw:5}") int deadbandKw) {
        this.pMaxKw = pMaxKw;
        this.rampKw = rampKw;
        this.socLow = socLow;
        this.socHigh = socHigh;
        this.minIntervalMs = minIntervalMs;
        this.deadbandKw = deadbandKw;
    }

    public record Verdict(int p, int q, int run, String reject, String note) {

        static Verdict reject(String why) {
            return new Verdict(0, 0, 0, why, null);
        }

        static Verdict allow(int p, int q, int run, String note) {
            return new Verdict(p, q, run, null, note);
        }
    }

    public Verdict check(int p, int q, boolean run, StationSnapshot s, long sinceLastCommandMs) {
        if (!s.connected()) {
            return Verdict.reject("采集链路断开（STALE），指令不下发");
        }
        if (s.socQuality() != Quality.GOOD) {
            return Verdict.reject("SOC 质量码为 " + Quality.name(s.socQuality()) + "，不参与控制");
        }
        if (s.hasFault()) {
            return Verdict.reject("PCS 故障字 0x" + Integer.toHexString(s.fault()) + " 非零，闭锁下发");
        }
        if (p > 0 && s.soc() <= socLow) {
            return Verdict.reject(String.format("SOC %.1f%% ≤ 放电下限 %.0f%%，拒绝放电", s.soc(), socLow));
        }
        if (p < 0 && s.soc() >= socHigh) {
            return Verdict.reject(String.format("SOC %.1f%% ≥ 充电上限 %.0f%%，拒绝充电", s.soc(), socHigh));
        }
        if (sinceLastCommandMs < minIntervalMs) {
            return Verdict.reject(String.format("距上次下发仅 %dms（下限 %dms），防抖拦截", sinceLastCommandMs, minIntervalMs));
        }

        StringBuilder note = new StringBuilder();
        int target = p;

        int rated = run ? pMaxKw : 0;
        if (Math.abs(target) > rated) {
            target = Integer.signum(target) * rated;
            note.append("限幅到额定 ").append(rated).append("kW；");
        }
        int delta = target - s.setP();
        if (Math.abs(delta) > rampKw) {
            target = s.setP() + Integer.signum(delta) * rampKw;
            note.append("变化率限幅 → ").append(target).append("kW（单次 ≤").append(rampKw).append("kW）；");
        }
        if (note.isEmpty()) {
            note.append("校验通过");
        }
        return Verdict.allow(target, q, run ? 1 : 0, note.toString());
    }

    public int deadbandKw() {
        return deadbandKw;
    }
}
