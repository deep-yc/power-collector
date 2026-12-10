package io.github.deepyc.power.control;

import io.github.deepyc.power.collect.CollectorService;
import io.github.deepyc.power.domain.Quality;
import io.github.deepyc.power.domain.Reading;

/**
 * 一次决策需要的站况快照。策略和控制都不直接碰采集器，只读这个不可变对象，
 * 这样「策略看到的」和「护栏校验的」保证是同一帧数据。
 */
public record StationSnapshot(
        boolean connected,
        double soc,
        int socQuality,
        int pcsP,
        int pcsState,
        int fault,
        int gridP,
        int loadP,
        int setP,
        int setQ,
        int cmd,
        long ts) {

    public static StationSnapshot of(CollectorService c) {
        return new StationSnapshot(
                c.connected(),
                val(c, "SOC", 0),
                quality(c, "SOC"),
                i(c, "PcsP"),
                i(c, "PcsState"),
                i(c, "PcsFault"),
                i(c, "GridP"),
                i(c, "LoadP"),
                i(c, "SetP"),
                i(c, "SetQ"),
                i(c, "Cmd"),
                System.currentTimeMillis());
    }

    private static double val(CollectorService c, String code, double dft) {
        Reading r = c.reading(code);
        return r == null ? dft : r.val();
    }

    private static int i(CollectorService c, String code) {
        return (int) Math.round(val(c, code, 0));
    }

    private static int quality(CollectorService c, String code) {
        Reading r = c.reading(code);
        return r == null ? Quality.BAD : r.quality();
    }

    public boolean hasFault() {
        return fault != 0;
    }
}
