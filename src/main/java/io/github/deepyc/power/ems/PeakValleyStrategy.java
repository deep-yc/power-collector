package io.github.deepyc.power.ems;

import io.github.deepyc.power.control.StationSnapshot;
import org.springframework.stereotype.Component;

/**
 * 峰谷套利 + 需量控制。
 *
 * <p>决策顺序（也是和面试官讲这个策略时的顺序）：
 * <pre>
 * 1. 安全兜底：SOC 到上下限就待机，不管电价多诱人
 * 2. 谷段：按额定功率充电，SOC 留 5% 裕量（别充到 100%，给调度留调频能力）
 * 3. 峰段：放电顶负荷，目标是"并网点不买电"，但不超过 PCS 额定
 * 4. 平段：不套利，只做需量控制——并网点超过需量线才放电
 * </pre>
 *
 * <p>平段那条最容易被忽略：很多站只在峰段放电，结果平段负荷爬升把月需量顶破，
 * 基本电费比套利赚的还贵。
 */
@Component
public class PeakValleyStrategy implements Strategy {

    private static final double SOC_MIN = 12;
    private static final double SOC_MAX = 92;
    private static final int PMAX_KW = 250;
    private static final int DISCHARGE_FLOOR_KW = 10;

    @Override
    public String name() {
        return "peak_valley";
    }

    @Override
    public Decision decide(StationSnapshot s, Tariff.Span slot) {
        long now = System.currentTimeMillis();
        double price = slot.price();
        String kind = slot.kind();

        if (s.soc() >= SOC_MAX && !Tariff.PEAK.equals(kind)) {
            return new Decision(now, name(), kind, price, 0, "待机",
                    String.format("SOC %.1f%% 已到充电上限 %.0f%%，谷段不再充电", s.soc(), SOC_MAX),
                    s.soc(), s.gridP(), s.loadP());
        }
        if (s.soc() <= SOC_MIN && Tariff.PEAK.equals(kind)) {
            return new Decision(now, name(), kind, price, 0, "待机",
                    String.format("SOC %.1f%% 已到放电下限 %.0f%%，峰段保留电量", s.soc(), SOC_MIN),
                    s.soc(), s.gridP(), s.loadP());
        }

        return switch (kind) {
            case Tariff.VALLEY -> {
                int p = (int) Math.round(-PMAX_KW * 0.8); // 200kW 充电
                yield new Decision(now, name(), kind, price, p, "充电",
                        String.format("谷段 %.2f 元/kWh，按 80%% 额定功率充电", price),
                        s.soc(), s.gridP(), s.loadP());
            }
            case Tariff.PEAK -> {
                int p = Math.min(PMAX_KW, Math.max(0, s.loadP() - DISCHARGE_FLOOR_KW));
                if (p <= 0) {
                    p = PMAX_KW / 2;
                }
                yield new Decision(now, name(), kind, price, p, "放电",
                        String.format("峰段 %.2f 元/kWh，放电顶住站内负荷 %d kW（并网点目标 ≈0）", price, s.loadP()),
                        s.soc(), s.gridP(), s.loadP());
            }
            default -> {
                int over = s.gridP() - Tariff.DEMAND_LIMIT_KW;
                if (over > 0) {
                    int p = Math.min(PMAX_KW, over);
                    yield new Decision(now, name(), kind, price, p, "需量削峰",
                            String.format("平段并网点 %d kW 超过需量线 %d kW，放电 %d kW 削峰", s.gridP(), Tariff.DEMAND_LIMIT_KW, p),
                            s.soc(), s.gridP(), s.loadP());
                }
                yield new Decision(now, name(), kind, price, 0, "待机",
                        String.format("平段且并网点 %d kW 低于需量线 %d kW，不动作", s.gridP(), Tariff.DEMAND_LIMIT_KW),
                        s.soc(), s.gridP(), s.loadP());
            }
        };
    }
}
