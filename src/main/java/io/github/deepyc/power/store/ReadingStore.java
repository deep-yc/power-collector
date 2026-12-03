package io.github.deepyc.power.store;

import io.github.deepyc.power.domain.Quality;
import io.github.deepyc.power.domain.Reading;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public class ReadingStore {

    private final JdbcTemplate jdbc;

    public ReadingStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void save(Reading r) {
        jdbc.update("INSERT INTO measurement(ts, code, raw, val, quality) VALUES (?, ?, ?, ?, ?)",
                r.ts(), r.code(), r.raw(), r.val(), r.quality());
    }

    public List<Reading> history(String code, int limit) {
        return jdbc.query("SELECT ts, code, raw, val, quality FROM measurement "
                        + "WHERE code = ? ORDER BY ts DESC LIMIT ?",
                (rs, i) -> new Reading(
                        rs.getString("code"),
                        null,
                        rs.getLong("raw"),
                        rs.getDouble("val"),
                        rs.getInt("quality"),
                        rs.getLong("ts")),
                code, limit);
    }

    public long count(String code) {
        Long n = jdbc.queryForObject("SELECT COUNT(*) FROM measurement WHERE code = ?", Long.class, code);
        return n == null ? 0 : n;
    }
}
