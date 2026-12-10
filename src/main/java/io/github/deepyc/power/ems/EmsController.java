package io.github.deepyc.power.ems;

import io.github.deepyc.power.control.AuditRepository;
import io.github.deepyc.power.control.ControlChannel;
import io.github.deepyc.power.control.ControlResult;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** EMS 的 REST 面：状态、策略开关、演示时段、手动下发、审计与曲线。 */
@RestController
@RequestMapping("/api/ems")
public class EmsController {

    private final EmsService ems;
    private final ControlChannel control;
    private final AuditRepository audit;
    private final Tariff tariff;

    public EmsController(EmsService ems, ControlChannel control, AuditRepository audit, Tariff tariff) {
        this.ems = ems;
        this.control = control;
        this.audit = audit;
        this.tariff = tariff;
    }

    @GetMapping("/status")
    public Map<String, Object> status() {
        return ems.status();
    }

    /** 策略切换：peak_valley（峰谷套利 + 需量控制）/ idle（只观察不下发）。 */
    @PostMapping("/strategy")
    public Map<String, Object> strategy(@RequestParam String name) {
        String applied = ems.setStrategy(name);
        return Map.of("strategy", applied);
    }

    /** 演示用时段：valley / flat / peak / auto。真实时钟下不必等到凌晨再演示充电。 */
    @PostMapping("/slot")
    public Map<String, Object> slot(@RequestParam String name) {
        String applied = ems.setSlot(name);
        return Map.of("slot", applied);
    }

    /** 手动下发，走和策略完全相同的护栏与回读链路——手动不是后门。 */
    @PostMapping("/manual")
    public ControlResult manual(@RequestParam int p,
                               @RequestParam(defaultValue = "0") int q,
                               @RequestParam(defaultValue = "true") boolean run) {
        return control.apply(p, q, run, "manual");
    }

    @GetMapping("/audit")
    public List<Map<String, Object>> audit(@RequestParam(defaultValue = "30") int limit) {
        return audit.recent(limit);
    }

    @GetMapping("/series")
    public List<EmsService.Sample> series(@RequestParam(defaultValue = "5") int minutes) {
        return ems.series(minutes);
    }

    @GetMapping("/decisions")
    public List<Decision> decisions(@RequestParam(defaultValue = "20") int limit) {
        return ems.decisions(limit);
    }

    @GetMapping("/tariff")
    public Map<String, Object> tariff() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("spans", tariff.table());
        m.put("demandLimitKw", Tariff.DEMAND_LIMIT_KW);
        m.put("peakPrice", tariff.peakPrice());
        m.put("valleyPrice", tariff.valleyPrice());
        return m;
    }
}
