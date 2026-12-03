package io.github.deepyc.power.store;

import io.github.deepyc.power.domain.Point;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public class PointRepository {

    private final JdbcTemplate jdbc;

    public PointRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<Point> findAll() {
        return jdbc.query("SELECT code, type, func, addr, raw_type, qty, scale_k, offset_b, deadband, unit "
                        + "FROM point ORDER BY id",
                (rs, i) -> new Point(
                        rs.getString("code"),
                        rs.getString("type"),
                        rs.getInt("func"),
                        rs.getInt("addr"),
                        rs.getString("raw_type"),
                        rs.getInt("qty"),
                        rs.getDouble("scale_k"),
                        rs.getDouble("offset_b"),
                        (Double) rs.getObject("deadband"),
                        rs.getString("unit")));
    }
}
