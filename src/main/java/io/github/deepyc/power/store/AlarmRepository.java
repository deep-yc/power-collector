package io.github.deepyc.power.store;

import io.github.deepyc.power.domain.Alarm;
import io.github.deepyc.power.domain.AlarmRule;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.List;

@Repository
public class AlarmRepository {

    private final JdbcTemplate jdbc;

    public AlarmRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<AlarmRule> rules() {
        return jdbc.query("SELECT id, code, op, t1, t2, duration_ms, level, message "
                        + "FROM alarm_rule WHERE enabled = TRUE ORDER BY id",
                (rs, i) -> new AlarmRule(
                        rs.getLong("id"),
                        rs.getString("code"),
                        rs.getString("op"),
                        rs.getDouble("t1"),
                        (Double) rs.getObject("t2"),
                        rs.getInt("duration_ms"),
                        rs.getString("level"),
                        rs.getString("message")));
    }

    public long open(String code, long ruleId, String level, String message, long ts, double val) {
        KeyHolder key = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO alarm(code, rule_id, level, message, status, start_ts, trigger_val, peak_val) "
                            + "VALUES (?,?,?,?, 'ACTIVE', ?,?,?)",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, code);
            ps.setLong(2, ruleId);
            ps.setString(3, level);
            ps.setString(4, message);
            ps.setLong(5, ts);
            ps.setDouble(6, val);
            ps.setDouble(7, val);
            return ps;
        }, key);
        Number n = key.getKey();
        return n == null ? -1 : n.longValue();
    }

    public void updatePeak(long id, double val) {
        jdbc.update("UPDATE alarm SET peak_val = GREATEST(peak_val, ?) WHERE id = ? AND status = 'ACTIVE'",
                val, id);
    }

    public void close(long id, long ts) {
        jdbc.update("UPDATE alarm SET status = 'RECOVERED', end_ts = ? WHERE id = ? AND status = 'ACTIVE'",
                ts, id);
    }

    public List<Alarm> active() {
        return jdbc.query("SELECT id, code, rule_id, level, message, status, start_ts, end_ts, trigger_val, peak_val "
                        + "FROM alarm WHERE status = 'ACTIVE' ORDER BY start_ts DESC",
                this::map);
    }

    public List<Alarm> recent(int limit) {
        return jdbc.query("SELECT id, code, rule_id, level, message, status, start_ts, end_ts, trigger_val, peak_val "
                        + "FROM alarm ORDER BY start_ts DESC LIMIT ?",
                this::map, limit);
    }

    private Alarm map(java.sql.ResultSet rs, int i) throws java.sql.SQLException {
        return new Alarm(
                rs.getLong("id"),
                rs.getString("code"),
                rs.getLong("rule_id"),
                rs.getString("level"),
                rs.getString("message"),
                rs.getString("status"),
                rs.getLong("start_ts"),
                (Long) rs.getObject("end_ts"),
                rs.getDouble("trigger_val"),
                rs.getDouble("peak_val"));
    }
}
