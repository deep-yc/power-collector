package io.github.deepyc.power.alert;

import io.github.deepyc.power.collect.CollectorService;
import io.github.deepyc.power.domain.AlarmRule;
import io.github.deepyc.power.domain.Quality;
import io.github.deepyc.power.domain.Reading;
import io.github.deepyc.power.store.AlarmRepository;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 告警状态机：NORMAL → PENDING（越限开始）→ ALARM（持续超过 duration）→ 恢复。
 * 关键约定：只有 GOOD 参与判定；STALE/BAD 一律跳过，避免断线时误报。
 */
@Service
public class AlertEngine {

    private static final Logger log = LoggerFactory.getLogger(AlertEngine.class);

    record State(String phase, long breachStart, Long alarmId, double peak) {
        static final State NORMAL = new State("NORMAL", 0, null, 0);
    }

    private final CollectorService collector;
    private final AlarmRepository repo;
    private final Map<Long, State> states = new ConcurrentHashMap<>();
    private List<AlarmRule> rules = List.of();

    public AlertEngine(CollectorService collector, AlarmRepository repo) {
        this.collector = collector;
        this.repo = repo;
    }

    @PostConstruct
    public void loadRules() {
        rules = repo.rules();
        log.info("loaded {} alarm rules", rules.size());
    }

    @Scheduled(fixedDelay = 1000)
    public void evaluate() {
        if (rules.isEmpty()) {
            return;
        }
        Map<String, Reading> byCode = new HashMap<>();
        for (Reading r : collector.latest()) {
            byCode.put(r.code(), r);
        }
        long now = System.currentTimeMillis();

        for (AlarmRule rule : rules) {
            Reading r = byCode.get(rule.code());
            if (r == null || r.quality() != Quality.GOOD) {
                continue; // 断线/无效值不参与告警判定
            }
            State s = states.getOrDefault(rule.id(), State.NORMAL);
            boolean breached = breached(rule, r.val());

            if (breached) {
                switch (s.phase()) {
                    case "NORMAL" -> states.put(rule.id(),
                            new State("PENDING", now, null, r.val()));
                    case "PENDING" -> {
                        double peak = Math.max(s.peak(), r.val());
                        if (now - s.breachStart() >= rule.durationMs()) {
                            long id = repo.open(rule.code(), rule.id(), rule.level(), rule.message(), now, r.val());
                            states.put(rule.id(), new State("ALARM", s.breachStart(), id, peak));
                            log.warn("ALARM opened: {} {} {} (id={})", rule.level(), rule.code(),
                                    rule.message(), id);
                        } else {
                            states.put(rule.id(), new State("PENDING", s.breachStart(), null, peak));
                        }
                    }
                    default -> {
                        if (s.alarmId() != null) {
                            repo.updatePeak(s.alarmId(), r.val());
                        }
                    }
                }
            } else if ("ALARM".equals(s.phase())) {
                if (s.alarmId() != null) {
                    repo.close(s.alarmId(), now);
                    log.info("ALARM recovered: {} {} (id={})", rule.code(), rule.message(), s.alarmId());
                }
                states.put(rule.id(), State.NORMAL);
            } else if ("PENDING".equals(s.phase())) {
                states.put(rule.id(), State.NORMAL);
            }
        }
    }

    private boolean breached(AlarmRule rule, double v) {
        return switch (rule.op()) {
            case "GT" -> v > rule.t1();
            case "LT" -> v < rule.t1();
            case "OUT" -> v < rule.t1() || (rule.t2() != null && v > rule.t2());
            default -> false;
        };
    }
}
