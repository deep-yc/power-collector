package io.github.deepyc.power.control;

import io.github.deepyc.power.domain.Quality;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * 护栏的五条规则，顺序和优先级都要固定：
 * 链路/质量 → 故障字 → SOC 边界 → 额定限幅 → 变化率。
 *
 * <p>限幅和拒绝必须分开测：限幅是"能做但只做这么多"，拒绝是"不能做"。
 * 两者混在一起时，现场会出现"策略以为在放电、实际被限到 0"的静默错误。
 */
class SetpointGuardTest {

    private final SetpointGuard guard = new SetpointGuard(250, 150, 12, 95, 900, 5);

    private static StationSnapshot snap(boolean connected, double soc, int setP, int cmd, int fault) {
        return new StationSnapshot(connected, soc, Quality.GOOD, 0, cmd, fault, 100, 120, setP, 0, cmd, 0);
    }

    private static StationSnapshot ok(double soc) {
        return snap(true, soc, 0, 0, 0);
    }

    @Test
    void rejectsWhenLinkDown() {
        var v = guard.check(100, 0, true, snap(false, 50, 0, 0, 0), Long.MAX_VALUE);
        assertNotNull(v.reject());
        assertEquals("采集链路断开（STALE），指令不下发", v.reject());
    }

    @Test
    void rejectsWhenQualityNotGood() {
        StationSnapshot s = new StationSnapshot(true, 50, Quality.STALE, 0, 0, 0, 100, 120, 0, 0, 0, 0);
        var v = guard.check(100, 0, true, s, Long.MAX_VALUE);
        assertNotNull(v.reject());
        assertEquals(true, v.reject().contains("质量码"));
    }

    @Test
    void rejectsWhenPcsFault() {
        var v = guard.check(100, 0, true, snap(true, 50, 0, 0, 1), Long.MAX_VALUE);
        assertNotNull(v.reject());
        assertEquals(true, v.reject().contains("0x1"));
    }

    @Test
    void rejectsChargeWhenSocAtHighLimit() {
        var v = guard.check(-100, 0, true, ok(95), Long.MAX_VALUE);
        assertNotNull(v.reject());
        assertEquals(true, v.reject().contains("充电上限"));
    }

    @Test
    void rejectsDischargeWhenSocAtLowLimit() {
        var v = guard.check(100, 0, true, ok(12), Long.MAX_VALUE);
        assertNotNull(v.reject());
        assertEquals(true, v.reject().contains("放电下限"));
    }

    @Test
    void clampsToRatedPowerInsteadOfRejecting() {
        // 目标 400kW 先限到额定 250kW，再受变化率约束（当前 0 → 单次最多 150kW）
        var v = guard.check(400, 0, true, ok(50), Long.MAX_VALUE);
        assertNull(v.reject());
        assertEquals(150, v.p());
        assertEquals(true, v.note().contains("限幅"));
        assertEquals(true, v.note().contains("变化率"));
    }

    @Test
    void clampsStepToRampLimit() {
        // 当前设点 100，目标 250：单次最多走 150kW，所以只能到 250 之内的 250？不，是 100+150=250
        var v1 = guard.check(250, 0, true, snap(true, 50, 100, 1, 0), Long.MAX_VALUE);
        assertEquals(250, v1.p());

        // 当前设点 -200，目标 +100：单次只能走到 -50
        var v2 = guard.check(100, 0, true, snap(true, 50, -200, 1, 0), Long.MAX_VALUE);
        assertNull(v2.reject());
        assertEquals(-50, v2.p());
        assertEquals(true, v2.note().contains("变化率"));
    }

    @Test
    void rejectsWhenCommandedTooFrequently() {
        var v = guard.check(50, 0, true, ok(50), 100);
        assertNotNull(v.reject());
        assertEquals(true, v.reject().contains("防抖"));
    }

    @Test
    void allowsNormalCommand() {
        var v = guard.check(120, 0, true, ok(50), Long.MAX_VALUE);
        assertNull(v.reject());
        assertEquals(120, v.p());
        assertEquals(1, v.run());
        assertEquals("校验通过", v.note());
    }
}
