package io.github.deepyc.power.ems;

import io.github.deepyc.power.control.StationSnapshot;
import io.github.deepyc.power.domain.Quality;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 策略层只回答"想出多少功率"。四个分支：谷充、峰放、平段需量削峰、SOC 到边界待机。
 */
class PeakValleyStrategyTest {

    private final PeakValleyStrategy strategy = new PeakValleyStrategy();
    private final Tariff tariff = new Tariff();

    private static StationSnapshot snap(double soc, int loadP) {
        int gridP = loadP; // 没出力时并网点就是负荷
        return new StationSnapshot(true, soc, Quality.GOOD, 0, 0, 0, gridP, loadP, 0, 0, 0, 0);
    }

    @Test
    void chargesAtValley() {
        var d = strategy.decide(snap(50, 120), tariff.byKind(Tariff.VALLEY));
        assertEquals("充电", d.action());
        assertEquals(-200, d.targetP());
        assertTrue(d.reason().contains("谷段"));
    }

    @Test
    void dischargesAtPeakToCoverLoad() {
        var d = strategy.decide(snap(80, 118), tariff.byKind(Tariff.PEAK));
        assertEquals("放电", d.action());
        // 放电顶住负荷，留 10kW 余量
        assertEquals(108, d.targetP());
    }

    @Test
    void peakDischargeCappedByRatedPower() {
        var d = strategy.decide(snap(80, 400), tariff.byKind(Tariff.PEAK));
        assertEquals(250, d.targetP());
    }

    @Test
    void doesNothingAtFlatWhenBelowDemandLimit() {
        var d = strategy.decide(snap(80, 120), tariff.byKind(Tariff.FLAT));
        assertEquals("待机", d.action());
        assertEquals(0, d.targetP());
    }

    @Test
    void shavesDemandAtFlatWhenGridOverLimit() {
        // 并网点 200kW > 需量线 180kW，放电 20kW
        StationSnapshot s = new StationSnapshot(true, 80, Quality.GOOD, 0, 0, 0, 200, 200, 0, 0, 0, 0);
        var d = strategy.decide(s, tariff.byKind(Tariff.FLAT));
        assertEquals("需量削峰", d.action());
        assertEquals(20, d.targetP());
    }

    @Test
    void stopsChargingAtSocCeiling() {
        var d = strategy.decide(snap(93, 120), tariff.byKind(Tariff.VALLEY));
        assertEquals("待机", d.action());
        assertEquals(0, d.targetP());
        assertTrue(d.reason().contains("上限"));
    }

    @Test
    void keepsEnergyAtSocFloorDuringPeak() {
        var d = strategy.decide(snap(10, 120), tariff.byKind(Tariff.PEAK));
        assertEquals("待机", d.action());
        assertEquals(0, d.targetP());
        assertTrue(d.reason().contains("下限"));
    }
}
