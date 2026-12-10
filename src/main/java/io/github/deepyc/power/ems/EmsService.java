package io.github.deepyc.power.ems;

import io.github.deepyc.power.collect.CollectorService;
import io.github.deepyc.power.control.ControlChannel;
import io.github.deepyc.power.control.ControlResult;
import io.github.deepyc.power.control.StationSnapshot;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * EMS 的调度循环：策略 → 护栏 → 下发 → 回读 → 记账。
 *
 * <p>1 秒一拍，跑在自己的单线程上。不用 @Scheduled 是因为 {@code apply()} 会阻塞等回读，
 * 和采集的调度线程共用线程池时，一次 2 秒的写重试会把采集轮询顶歪——这个坑值得记：
 * "控制回路阻塞调度线程"在真实 EMS 里表现为数据刷新周期性卡顿。
 */
@Service
public class EmsService {

    private static final Logger log = LoggerFactory.getLogger(EmsService.class);

    public record Sample(long ts, int soc, int setP, int pcsP, int gridP, int loadP) {
    }

    private static final double SOC_MIN = 12;
    private static final double SOC_MAX = 92;
    private static final int MAX_SERIES = 1800;
    private static final int MAX_LOG = 200;

    private final CollectorService collector;
    private final ControlChannel control;
    private final Tariff tariff;
    private final PeakValleyStrategy peakValley;
    private final double accel;

    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "ems-loop");
        t.setDaemon(true);
        return t;
    });

    private final Deque<Sample> series = new ConcurrentLinkedDeque<>();
    private final Deque<Decision> decisions = new ConcurrentLinkedDeque<>();

    private volatile String strategyName = "peak_valley";
    private volatile String forcedSlot; // null = 按时钟
    private volatile Decision lastDecision;
    private volatile double cumChargeKwh;
    private volatile double cumDischargeKwh;
    private volatile double revenueYuan;

    public EmsService(CollectorService collector, ControlChannel control, Tariff tariff,
                      PeakValleyStrategy peakValley,
                      @Value("${sim.accel:60}") double accel) {
        this.collector = collector;
        this.control = control;
        this.tariff = tariff;
        this.peakValley = peakValley;
        this.accel = accel;
    }

    @PostConstruct
    public void start() {
        scheduler.scheduleWithFixedDelay(this::tickSafely, 2, 1, TimeUnit.SECONDS);
        log.info("EMS loop started (strategy={}, accel={}x)", strategyName, accel);
    }

    private void tickSafely() {
        try {
            tick();
        } catch (Exception e) {
            log.error("ems tick failed: {}", e.toString());
        }
    }

    private void tick() {
        StationSnapshot s = StationSnapshot.of(collector);
        Tariff.Span slot = forcedSlot == null ? tariff.at(LocalTime.now()) : tariff.byKind(forcedSlot);

        Decision d = "idle".equals(strategyName)
                ? new Decision(System.currentTimeMillis(), "idle", slot.kind(), slot.price(), 0, "待机",
                "策略已切到 idle，只观察不动作", s.soc(), s.gridP(), s.loadP())
                : peakValley.decide(s, slot);

        d = sanitize(d, s);

        boolean wantRun = d.targetP() != 0;
        if (Math.abs(d.targetP() - s.setP()) > 15 || wantRun != (s.cmd() == 1)) {
            ControlResult r = control.apply(d.targetP(), 0, wantRun, "strategy");
            if (!r.ok()) {
                log.debug("strategy command not applied: {} {}", r.stage(), r.message());
            }
        }

        // 电量记账：正功率是放电，负功率是充电
        double energyKwh = s.pcsP() * accel / 3600.0;
        if (energyKwh >= 0) {
            cumDischargeKwh += energyKwh;
        } else {
            cumChargeKwh += -energyKwh;
        }
        revenueYuan = cumDischargeKwh * tariff.peakPrice() - cumChargeKwh * tariff.valleyPrice();

        lastDecision = d;
        pushSeries(new Sample(System.currentTimeMillis(), (int) Math.round(s.soc()),
                s.setP(), s.pcsP(), s.gridP(), s.loadP()));
        pushDecision(d);
    }

    /** 策略可以"想"任何值，但 SOC 边界在这里再兜一层，避免每秒钟往审计表里灌一条拒绝。 */
    private Decision sanitize(Decision d, StationSnapshot s) {
        if (d.targetP() > 0 && s.soc() <= SOC_MIN) {
            return new Decision(d.ts(), d.strategy(), d.slot(), d.price(), 0, "待机",
                    String.format("SOC %.1f%% ≤ %.0f%%，本应放电 %d kW，已改为待机", s.soc(), SOC_MIN, d.targetP()),
                    d.soc(), d.gridP(), d.loadP());
        }
        if (d.targetP() < 0 && s.soc() >= SOC_MAX) {
            return new Decision(d.ts(), d.strategy(), d.slot(), d.price(), 0, "待机",
                    String.format("SOC %.1f%% ≥ %.0f%%，本应充电 %d kW，已改为待机", s.soc(), SOC_MAX, Math.abs(d.targetP())),
                    d.soc(), d.gridP(), d.loadP());
        }
        return d;
    }

    private void pushSeries(Sample s) {
        series.addLast(s);
        while (series.size() > MAX_SERIES) {
            series.pollFirst();
        }
    }

    private void pushDecision(Decision d) {
        Decision prev = decisions.peekLast();
        boolean changed = prev == null
                || !prev.action().equals(d.action())
                || Math.abs(prev.targetP() - d.targetP()) > 10;
        if (!changed) {
            return;
        }
        decisions.addLast(d);
        while (decisions.size() > MAX_LOG) {
            decisions.pollFirst();
        }
    }

    public Map<String, Object> status() {
        StationSnapshot s = StationSnapshot.of(collector);
        Tariff.Span slot = forcedSlot == null ? tariff.at(LocalTime.now()) : tariff.byKind(forcedSlot);
        ControlResult cr = control.last();

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("strategy", strategyName);
        m.put("slot", Map.of("kind", slot.kind(), "price", slot.price(), "forced", forcedSlot != null));
        m.put("soc", Math.round(s.soc() * 10) / 10.0);
        m.put("soh", readingVal("SOH"));
        m.put("pcsP", s.pcsP());
        m.put("setP", s.setP());
        m.put("gridP", s.gridP());
        m.put("loadP", s.loadP());
        m.put("pcsState", s.pcsState());
        m.put("fault", s.fault());
        m.put("connected", s.connected());
        m.put("demandLimitKw", Tariff.DEMAND_LIMIT_KW);
        m.put("chargeKwh", round2(cumChargeKwh));
        m.put("dischargeKwh", round2(cumDischargeKwh));
        m.put("revenueYuan", round2(revenueYuan));
        m.put("lastDecision", lastDecision);
        m.put("lastControl", Map.of(
                "ok", cr.ok(),
                "stage", cr.stage(),
                "targetP", cr.targetP(),
                "actualP", cr.actualP(),
                "message", cr.message(),
                "costMs", cr.costMs()));
        m.put("auditStats", auditStatsSafe());
        return m;
    }

    private Map<String, Object> auditStatsSafe() {
        try {
            return control.auditStats();
        } catch (Exception e) {
            return Map.of();
        }
    }

    private double readingVal(String code) {
        var r = collector.reading(code);
        return r == null ? 0 : r.val();
    }

    private static double round2(double v) {
        return Math.round(v * 100) / 100.0;
    }

    public List<Sample> series(int minutes) {
        long from = System.currentTimeMillis() - Math.max(1, minutes) * 60_000L;
        List<Sample> out = new ArrayList<>();
        for (Sample s : series) {
            if (s.ts() >= from) {
                out.add(s);
            }
        }
        return out;
    }

    public List<Decision> decisions(int limit) {
        List<Decision> all = new ArrayList<>(decisions);
        int from = Math.max(0, all.size() - Math.max(1, Math.min(limit, MAX_LOG)));
        List<Decision> out = new ArrayList<>(all.subList(from, all.size()));
        java.util.Collections.reverse(out);
        return out;
    }

    public String setStrategy(String name) {
        if (!List.of("peak_valley", "idle").contains(name)) {
            throw new IllegalArgumentException("unknown strategy: " + name);
        }
        strategyName = name;
        return strategyName;
    }

    /** 演示用：强制时段（谷/平/峰），不必等到真实的 23 点。传空或 auto 恢复按时钟。 */
    public String setSlot(String name) {
        if (name == null || name.isBlank() || "auto".equals(name)) {
            forcedSlot = null;
        } else if ("谷".equals(name) || "valley".equals(name)) {
            forcedSlot = Tariff.VALLEY;
        } else if ("平".equals(name) || "flat".equals(name)) {
            forcedSlot = Tariff.FLAT;
        } else if ("峰".equals(name) || "peak".equals(name)) {
            forcedSlot = Tariff.PEAK;
        } else {
            throw new IllegalArgumentException("unknown slot: " + name);
        }
        return forcedSlot == null ? "auto" : forcedSlot;
    }

    public String strategyName() {
        return strategyName;
    }

    public String forcedSlot() {
        return forcedSlot;
    }

    @PreDestroy
    public void stop() {
        scheduler.shutdownNow();
    }
}
