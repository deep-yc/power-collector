package io.github.deepyc.power.store;

import io.github.deepyc.power.collect.CollectorService;
import io.github.deepyc.power.domain.Point;
import com.fasterxml.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 点表导入：把 device-onboard-agent 盲探产出的 JSON 点表落进采集平台。
 *
 * <p>两个项目的字段并不天然对齐，这里是唯一的契约点：
 * <ul>
 *   <li>agent 的 {@code type} 是 U16/S16/U32/S32/F32，采集侧只有 u16/s16/u32/f32（没有 s32）</li>
 *   <li>agent 带 {@code endian}，采集侧固定按大端（ABCD）解码，所以非 ABCD/AB 的点必须拒绝，
 *       否则导入成功、数据全错——这比导入失败更糟</li>
 *   <li>agent 没有 qty，采集侧要 qty：由类型宽度推出来（2 字节=1，4 字节=2）</li>
 *   <li>agent 的 scale/offset 对应采集侧的 scale_k/offset_b</li>
 * </ul>
 *
 * <p>三条防误伤规则：编码重复不落库；同功能码下地址区间重叠不落库；
 * 与已有点位同名但定义不同时默认拒绝（要覆盖得显式 {@code replace=true}）——
 * 否则导入一张新设备的点表会顺手把现有点位的地址改掉，采集全乱。
 */
@Service
public class PointImportService {

    private static final Logger log = LoggerFactory.getLogger(PointImportService.class);

    /** 一条导入结果里的问题。index 是原始 JSON 数组下标，方便对着文件排查。 */
    public record Issue(int index, String code, String reason) {
    }

    public record Report(int total, int imported, int updated, int unchanged,
                         List<Issue> issues, boolean dryRun) {
    }

    record Plan(List<Point> upserts, List<Issue> issues, int total, int unchanged) {
    }

    private final JdbcTemplate jdbc;
    private final PointRepository pointRepository;
    private final CollectorService collector;

    public PointImportService(JdbcTemplate jdbc, PointRepository pointRepository, CollectorService collector) {
        this.jdbc = jdbc;
        this.pointRepository = pointRepository;
        this.collector = collector;
    }

    public Report importPoints(JsonNode payload, boolean replace, boolean dryRun) {
        if (payload == null || !payload.isArray()) {
            throw new IllegalArgumentException("点表必须是 JSON 数组");
        }
        List<Point> existing = pointRepository.findAll();
        Plan plan = validate(payload, existing, replace);

        Map<String, Boolean> existingCodes = new HashMap<>();
        for (Point e : existing) {
            existingCodes.put(e.code(), true);
        }
        int updated = 0;
        if (!dryRun) {
            for (Point p : plan.upserts()) {
                if (existingCodes.containsKey(p.code())) {
                    updated++;
                }
                jdbc.update("MERGE INTO point (code, type, func, addr, raw_type, qty, scale_k, offset_b, deadband, unit) "
                                + "KEY(code) VALUES (?,?,?,?,?,?,?,?,?,?)",
                        p.code(), p.type(), p.func(), p.addr(), p.rawType(), p.qty(),
                        p.scale(), p.offset(), p.deadband(), p.unit());
            }
            collector.reloadPoints();
            log.info("point table imported: upsert={} updated={} unchanged={} issues={}",
                    plan.upserts().size(), updated, plan.unchanged(), plan.issues().size());
        }
        return new Report(plan.total(), plan.upserts().size() - updated, updated,
                plan.unchanged(), plan.issues(), dryRun);
    }

    /** 纯函数校验，便于单测：不合格的点不落库，但每一条都要给出原因。 */
    static Plan validate(JsonNode payload, List<Point> existing, boolean replace) {
        List<Point> upserts = new ArrayList<>();
        List<Issue> issues = new ArrayList<>();
        Map<String, Point> byCode = new HashMap<>();
        for (Point e : existing) {
            byCode.put(e.code(), e);
        }

        // 同功能码下已占用的地址区间：func -> {start, end, code}
        Map<Integer, List<Object[]>> occupied = new LinkedHashMap<>();
        for (Point e : existing) {
            if (e.func() < 1 || e.func() > 4) {
                continue;
            }
            occupied.computeIfAbsent(e.func(), k -> new ArrayList<>())
                    .add(new Object[]{e.addr(), e.addr() + Math.max(1, e.qty()), e.code()});
        }

        int total = payload.size();
        int unchanged = 0;
        Map<String, Integer> seen = new HashMap<>();
        for (int i = 0; i < total; i++) {
            JsonNode n = payload.get(i);
            String rawCode = n.path("code").asText("").trim();
            String code = sanitize(rawCode);

            if (code.isEmpty()) {
                issues.add(new Issue(i, rawCode, "code 为空或含非法字符"));
                continue;
            }
            if (code.length() > 32) {
                issues.add(new Issue(i, code, "code 超过 32 字符"));
                continue;
            }
            if (seen.containsKey(code)) {
                issues.add(new Issue(i, code, "本条 JSON 内 code 重复（首次出现在第 " + (seen.get(code) + 1) + " 条）"));
                continue;
            }

            int func = n.path("fc").asInt(-1);
            if (func != 3 && func != 4) {
                issues.add(new Issue(i, code, "功能码 " + func + " 暂不支持，只接受 3（保持寄存器）/4（输入寄存器）"));
                continue;
            }

            String typeName = n.path("type").asText("").toUpperCase(Locale.ROOT);
            String rawType;
            int qty;
            switch (typeName) {
                case "U16" -> {
                    rawType = "u16";
                    qty = 1;
                }
                case "S16" -> {
                    rawType = "s16";
                    qty = 1;
                }
                case "U32" -> {
                    rawType = "u32";
                    qty = 2;
                }
                case "F32" -> {
                    rawType = "f32";
                    qty = 2;
                }
                case "S32" -> {
                    issues.add(new Issue(i, code, "类型 S32 采集侧未实现（只支持 u16/s16/u32/f32），跳过"));
                    continue;
                }
                default -> {
                    issues.add(new Issue(i, code, "未知类型 " + typeName));
                    continue;
                }
            }

            String endian = n.path("endian").asText("").toUpperCase(Locale.ROOT);
            String expected = qty == 1 ? "AB" : "ABCD";
            if (!expected.equals(endian)) {
                issues.add(new Issue(i, code, "字节序 " + endian + " 暂不支持（采集侧固定按 " + expected
                        + " 解码），导入后数据会全错，因此拒绝"));
                continue;
            }

            int addr = n.path("addr").asInt(-1);
            if (addr < 0 || addr + qty > 65536) {
                issues.add(new Issue(i, code, "地址 " + addr + " 越界"));
                continue;
            }

            double scale = n.hasNonNull("scale") ? n.get("scale").asDouble(1) : 1;
            double offset = n.hasNonNull("offset") ? n.get("offset").asDouble(0) : 0;
            if (!Double.isFinite(scale) || !Double.isFinite(offset)) {
                issues.add(new Issue(i, code, "scale/offset 不是有限数"));
                continue;
            }

            Point old = byCode.get(code);
            if (old != null) {
                if (sameDefinition(old, func, addr, rawType, qty, scale, offset)) {
                    unchanged++;
                    continue;
                }
                if (!replace) {
                    issues.add(new Issue(i, code, "已存在同名点位但定义不同（原 addr=" + old.addr()
                            + " " + old.rawType() + "，本次 addr=" + addr + " " + rawType
                            + "）；确认覆盖请加 replace=true"));
                    continue;
                }
                // 覆盖：把自己原来的地址区间腾出来，避免和自己判重叠
                List<Object[]> spans = occupied.get(old.func());
                if (spans != null) {
                    spans.removeIf(s -> s[2].equals(code));
                }
            }

            List<Object[]> spans = occupied.computeIfAbsent(func, k -> new ArrayList<>());
            String clash = null;
            for (Object[] s : spans) {
                int start = (Integer) s[0];
                int end = (Integer) s[1];
                if (addr < end && start < addr + qty) {
                    clash = (String) s[2];
                    break;
                }
            }
            if (clash != null) {
                issues.add(new Issue(i, code, "地址区间 [" + addr + "," + (addr + qty) + ") 与 " + clash + " 重叠"));
                continue;
            }

            String unit = n.path("unit").asText("");
            if (unit.length() > 16) {
                unit = unit.substring(0, 16);
            }
            spans.add(new Object[]{addr, addr + qty, code});
            seen.put(code, i);
            upserts.add(new Point(code, "YC", func, addr, rawType, qty, scale, offset, null, unit));
        }
        return new Plan(upserts, issues, total, unchanged);
    }

    private static boolean sameDefinition(Point old, int func, int addr, String rawType,
                                          int qty, double scale, double offset) {
        return old.func() == func
                && old.addr() == addr
                && old.rawType().equalsIgnoreCase(rawType)
                && old.qty() == qty
                && Math.abs(old.scale() - scale) < 1e-9
                && Math.abs(old.offset() - offset) < 1e-9;
    }

    private static String sanitize(String code) {
        return code == null ? "" : code.replaceAll("[^A-Za-z0-9_]", "");
    }
}
