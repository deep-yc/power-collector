package io.github.deepyc.power.control;

import io.github.deepyc.power.collect.CollectorService;
import io.github.deepyc.power.collect.ModbusClient;
import io.github.deepyc.power.domain.Quality;
import io.github.deepyc.power.domain.Reading;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 下发通道：护栏校验 → FC16 整块写 → 回读比对 → 重试 → 回滚 → 审计。
 *
 * <p>为什么必须回读：Modbus 写成功只代表"帧被 ACK 了"，不代表寄存器真的变了。
 * 现场出现过网关吞写、双主站抢写、PCS 在故障态忽略设点，设备照样回正常响应。
 * 所以判定标准是"回读值 == 目标值"，不是"写请求没报错"。
 *
 * <p>回读失败的处理是回滚到 0（待机），而不是保留一个不知道生效没生效的设点。
 */
@Component
public class ControlChannel {

    private static final Logger log = LoggerFactory.getLogger(ControlChannel.class);

    /** 遥调区基址，与 data.sql 的 SetP/SetQ/Cmd 一致。 */
    public static final int REG_BASE = 200;
    private static final int MAX_ATTEMPTS = 3;

    private final ModbusClient client;
    private final CollectorService collector;
    private final SetpointGuard guard;
    private final AuditRepository audit;

    private final ReentrantLock lock = new ReentrantLock();
    private volatile long lastCommandTs;
    private volatile long rollbackLatchUntil;
    private volatile ControlResult lastResult = ControlResult.idle();
    private volatile String lastRejectReason;
    private volatile long lastRejectTs;
    private volatile long appliedP;
    private volatile long appliedTs;

    public ControlChannel(ModbusClient client, CollectorService collector,
                          SetpointGuard guard, AuditRepository audit) {
        this.client = client;
        this.collector = collector;
        this.guard = guard;
        this.audit = audit;
    }

    public ControlResult apply(int p, int q, boolean run, String source) {
        long t0 = System.currentTimeMillis();
        boolean locked = false;
        try {
            locked = lock.tryLock(1500, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (!locked) {
            return record(t0, source, p, q, run ? 1 : 0, null, "REJECTED", "上一次下发仍在进行中", 0);
        }
        try {
            StationSnapshot s = StationSnapshot.of(collector);
            long since = lastCommandTs == 0 ? Long.MAX_VALUE : t0 - lastCommandTs;

            if (t0 < rollbackLatchUntil) {
                return record(t0, source, p, q, run ? 1 : 0, s.pcsP(), "REJECTED",
                        "回滚后闭锁中（剩余 " + (rollbackLatchUntil - t0) / 1000 + "s），等设备状态稳定再发", s.pcsP());
            }

            SetpointGuard.Verdict v = guard.check(p, q, run, s, since);
            if (v.reject() != null) {
                log.warn("command rejected ({}): {}", source, v.reject());
                return record(t0, source, p, q, run ? 1 : 0, s.pcsP(), "REJECTED", v.reject(), s.pcsP());
            }

            int[] target = {v.p(), v.q(), v.run()};
            if (Math.abs(v.p() - s.setP()) <= guard.deadbandKw() && v.run() == s.cmd()) {
                return record(t0, source, target[0], target[1], target[2], s.pcsP(),
                        "SKIPPED", "目标与回读一致（死区 " + guard.deadbandKw() + "kW 内），不重复下发", s.pcsP());
            }

            int[] back = null;
            String failure = null;
            for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
                if (!client.isConnected()) {
                    failure = "写前链路断开";
                    break;
                }
                try {
                    client.writeMultiple(REG_BASE, target).get(900, TimeUnit.MILLISECONDS);
                    back = readback();
                    if (back != null && Arrays.equals(back, target)) {
                        publish(back);
                        lastCommandTs = System.currentTimeMillis();
                        appliedP = target[0];
                        appliedTs = lastCommandTs;
                        log.info("command verified ({}): P={}kW Q={}kvar run={} attempt={} {}",
                                source, target[0], target[1], target[2], attempt, v.note());
                        return record(t0, source, target[0], target[1], target[2], back[0],
                                "VERIFIED", "第 " + attempt + " 次回读一致；" + v.note(), back[0]);
                    }
                    failure = "回读不一致：目标 " + Arrays.toString(target) + " 实际 " + Arrays.toString(back);
                } catch (Exception e) {
                    failure = "写失败：" + e.getMessage();
                }
                sleep(120);
            }

            // 回读始终对不上 → 回滚到待机，绝不保留一个"可能生效也可能没生效"的设点
            try {
                client.writeMultiple(REG_BASE, new int[]{0, 0, 0}).get(900, TimeUnit.MILLISECONDS);
                int[] zero = readback();
                if (zero != null) {
                    publish(zero);
                }
            } catch (Exception e) {
                log.error("rollback failed: {}", e.toString());
            }
            log.error("command rolled back ({}): {} → {}", source, failure, v.note());
            rollbackLatchUntil = System.currentTimeMillis() + 5000;
            return record(t0, source, target[0], target[1], target[2], 0,
                    "ROLLED_BACK", "写入未生效已回滚待机并闭锁 5s：" + failure, 0);
        } finally {
            if (locked) {
                lock.unlock();
            }
        }
    }

    private int[] readback() throws Exception {
        ModbusClient.Resp r = client.read(3, REG_BASE, 3).get(900, TimeUnit.MILLISECONDS);
        byte[] d = r.data();
        if (d.length < 6) {
            return null;
        }
        return new int[]{
                (short) (((d[0] & 0xFF) << 8) | (d[1] & 0xFF)),
                (short) (((d[2] & 0xFF) << 8) | (d[3] & 0xFF)),
                ((d[4] & 0xFF) << 8) | (d[5] & 0xFF)};
    }

    /** 把设备里真实生效的设定值回灌到采集链路：大屏、Redis、时序库看到的是设备状态，不是我的意图。 */
    private void publish(int[] setpoints) {
        long ts = System.currentTimeMillis();
        collector.publish(new Reading("SetP", "YC", setpoints[0], setpoints[0], Quality.GOOD, ts));
        collector.publish(new Reading("SetQ", "YC", setpoints[1], setpoints[1], Quality.GOOD, ts));
        collector.publish(new Reading("Cmd", "YC", setpoints[2], setpoints[2], Quality.GOOD, ts));
    }

    private ControlResult record(long t0, String source, int p, int q, int run,
                                 Integer actualP, String result, String reason, int costHint) {
        long cost = System.currentTimeMillis() - t0;
        // 同一条拒绝原因 3 秒内只落一条，否则设备故障时审计表会被刷成流水账
        boolean dup = "REJECTED".equals(result) && reason != null
                && reason.equals(lastRejectReason) && t0 - lastRejectTs < 3000;
        if (!dup) {
            audit.save(t0, source, p, q, run, actualP, result, reason,
                    costHint > 0 && result.equals("REJECTED") ? 0 : (int) cost);
            if ("REJECTED".equals(result)) {
                lastRejectReason = reason;
                lastRejectTs = t0;
            }
        }
        ControlResult cr = new ControlResult("VERIFIED".equals(result) || "SKIPPED".equals(result),
                result, p, actualP == null ? 0 : actualP, reason, cost);
        lastResult = cr;
        return cr;
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    public ControlResult last() {
        return lastResult;
    }

    public java.util.Map<String, Object> auditStats() {
        return audit.stats();
    }

    public long lastCommandTs() {
        return lastCommandTs;
    }
}
