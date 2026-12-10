package io.github.deepyc.power.control;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 指令审计：每一条下发（含被拒绝的）都落库，事后能回答"这一秒是谁改了功率"。 */
@Repository
public class AuditRepository {

    private final JdbcTemplate jdbc;

    public AuditRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void save(long ts, String source, int targetP, int targetQ, int run,
                     Integer actualP, String result, String reason, int costMs) {
        jdbc.update("INSERT INTO control_audit (ts, source, target_p, target_q, run, actual_p, result, reason, cost_ms) "
                        + "VALUES (?,?,?,?,?,?,?,?,?)",
                ts, source, targetP, targetQ, run, actualP, result, truncate(reason), costMs);
    }

    public List<Map<String, Object>> recent(int limit) {
        List<Map<String, Object>> out = new ArrayList<>();
        jdbc.query("SELECT ts, source, target_p, target_q, run, actual_p, result, reason, cost_ms "
                        + "FROM control_audit ORDER BY id DESC LIMIT ?",
                rs -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("ts", rs.getLong("ts"));
                    m.put("source", rs.getString("source"));
                    m.put("targetP", rs.getInt("target_p"));
                    m.put("targetQ", rs.getInt("target_q"));
                    m.put("run", rs.getInt("run"));
                    m.put("actualP", rs.getObject("actual_p"));
                    m.put("result", rs.getString("result"));
                    m.put("reason", rs.getString("reason"));
                    m.put("costMs", rs.getInt("cost_ms"));
                    out.add(m);
                }, Math.max(1, Math.min(limit, 200)));
        return out;
    }

    public Map<String, Object> stats() {
        Map<String, Object> m = new LinkedHashMap<>();
        jdbc.query("SELECT result, COUNT(*) c FROM control_audit GROUP BY result",
                rs -> {
                    m.put(rs.getString("result"), rs.getInt("c"));
                });
        return m;
    }

    private static String truncate(String s) {
        if (s == null) {
            return null;
        }
        return s.length() <= 240 ? s : s.substring(0, 240);
    }
}
