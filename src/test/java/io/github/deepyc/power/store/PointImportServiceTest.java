package io.github.deepyc.power.store;

import io.github.deepyc.power.domain.Point;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 导入契约的边界：类型、字节序、功能码、编码重复、地址重叠、同名覆盖。
 *
 * <p>重点是"宁可拒绝，不要导入错"：字节序不对的点如果放进去，采集会一直读出
 * 一个看起来正常、实际全错的值——这类错误在现场比导入失败难查一百倍。
 */
class PointImportServiceTest {

    private static final ObjectMapper M = new ObjectMapper();

    private static JsonNode json(String s) throws Exception {
        return M.readTree(s);
    }

    private static final List<Point> EXISTING = List.of(
            new Point("SOC", "YC", 3, 3, "u16", 1, 1, 0, null, "%"));

    @Test
    void mapsTypesAndKeepsScale() throws Exception {
        var plan = PointImportService.validate(json("""
                [
                  {"code":"Uab","fc":3,"addr":8192,"type":"F32","endian":"ABCD","scale":0.1,"offset":0,"unit":"V"},
                  {"code":"Freq","fc":3,"addr":8252,"type":"U16","endian":"AB","scale":0.01,"offset":0,"unit":"Hz"}
                ]"""), EXISTING, false);

        assertEquals(2, plan.upserts().size());
        assertEquals(0, plan.issues().size());

        Point uab = plan.upserts().get(0);
        assertEquals("f32", uab.rawType());
        assertEquals(2, uab.qty());
        assertEquals(0.1, uab.scale(), 1e-9);
        assertEquals("V", uab.unit());
        assertEquals(3, uab.func());

        Point freq = plan.upserts().get(1);
        assertEquals("u16", freq.rawType());
        assertEquals(1, freq.qty());
        assertEquals(0.01, freq.scale(), 1e-9);
    }

    @Test
    void rejectsNonBigEndian() throws Exception {
        var plan = PointImportService.validate(json("""
                [{"code":"P44","fc":3,"addr":44,"type":"U16","endian":"BA","scale":1,"offset":0,"unit":""}]"""),
                EXISTING, false);

        assertEquals(0, plan.upserts().size());
        assertEquals(1, plan.issues().size());
        assertTrue(plan.issues().get(0).reason().contains("字节序 BA 暂不支持"));
    }

    @Test
    void rejectsS32() throws Exception {
        var plan = PointImportService.validate(json("""
                [{"code":"E1","fc":3,"addr":100,"type":"S32","endian":"ABCD","scale":1,"offset":0,"unit":""}]"""),
                EXISTING, false);
        assertEquals(0, plan.upserts().size());
        assertTrue(plan.issues().get(0).reason().contains("S32"));
    }

    @Test
    void rejectsBitFunctionCodes() throws Exception {
        var plan = PointImportService.validate(json("""
                [{"code":"DI0","fc":2,"addr":0,"type":"U16","endian":"AB","scale":1,"offset":0,"unit":""}]"""),
                EXISTING, false);
        assertEquals(0, plan.upserts().size());
        assertTrue(plan.issues().get(0).reason().contains("功能码 2"));
    }

    @Test
    void rejectsDuplicateCodeInsidePayload() throws Exception {
        var plan = PointImportService.validate(json("""
                [{"code":"A","fc":3,"addr":500,"type":"U16","endian":"AB","scale":1,"offset":0,"unit":""},
                 {"code":"A","fc":3,"addr":501,"type":"U16","endian":"AB","scale":1,"offset":0,"unit":""}]"""),
                EXISTING, false);
        assertEquals(1, plan.upserts().size());
        assertTrue(plan.issues().get(0).reason().contains("code 重复"));
    }

    @Test
    void rejectsOverlapWithExistingPoint() throws Exception {
        // 已有点 SOC 占 HR3
        var plan = PointImportService.validate(json("""
                [{"code":"Fake","fc":3,"addr":3,"type":"U16","endian":"AB","scale":1,"offset":0,"unit":""}]"""),
                EXISTING, false);
        assertEquals(0, plan.upserts().size());
        assertTrue(plan.issues().get(0).reason().contains("与 SOC 重叠"));
    }

    @Test
    void rejectsOverlapInsidePayload() throws Exception {
        // f32 占 2 个寄存器：8192-8193；下一个从 8193 开始就重叠
        var plan = PointImportService.validate(json("""
                [{"code":"A","fc":3,"addr":8192,"type":"F32","endian":"ABCD","scale":1,"offset":0,"unit":"V"},
                 {"code":"B","fc":3,"addr":8193,"type":"F32","endian":"ABCD","scale":1,"offset":0,"unit":"V"}]"""),
                EXISTING, false);
        assertEquals(1, plan.upserts().size());
        assertTrue(plan.issues().get(0).reason().contains("与 A 重叠"));
    }

    @Test
    void allowsAdjacentRegisters() throws Exception {
        var plan = PointImportService.validate(json("""
                [{"code":"A","fc":3,"addr":8192,"type":"F32","endian":"ABCD","scale":1,"offset":0,"unit":"V"},
                 {"code":"B","fc":3,"addr":8194,"type":"F32","endian":"ABCD","scale":1,"offset":0,"unit":"V"}]"""),
                EXISTING, false);
        assertEquals(2, plan.upserts().size());
        assertEquals(0, plan.issues().size());
    }

    @Test
    void sanitizesCodeAndDefaultsUnit() throws Exception {
        var plan = PointImportService.validate(json("""
                [{"code":"U-a.b","fc":3,"addr":900,"type":"U16","endian":"AB","scale":1,"offset":0}]"""),
                EXISTING, false);
        assertEquals("Uab", plan.upserts().get(0).code());
        assertEquals("", plan.upserts().get(0).unit());
        assertNull(plan.upserts().get(0).deadband());
    }

    @Test
    void treatsIdenticalRedefinitionAsUnchanged() throws Exception {
        // 与已有点定义完全一致：重复导入应当幂等，不报冲突也不重复写
        var plan = PointImportService.validate(json("""
                [{"code":"SOC","fc":3,"addr":3,"type":"U16","endian":"AB","scale":1,"offset":0,"unit":"%"}]"""),
                EXISTING, false);
        assertEquals(0, plan.upserts().size());
        assertEquals(1, plan.unchanged());
        assertEquals(0, plan.issues().size());
    }

    @Test
    void rejectsSilentOverwriteOfDifferentDefinition() throws Exception {
        // 同名但地址变了：默认必须拒绝，否则导一张新设备的表会顺手改掉现有点位
        var plan = PointImportService.validate(json("""
                [{"code":"SOC","fc":3,"addr":50,"type":"U16","endian":"AB","scale":1,"offset":0,"unit":"%"}]"""),
                EXISTING, false);
        assertEquals(0, plan.upserts().size());
        assertTrue(plan.issues().get(0).reason().contains("replace=true"));
    }

    @Test
    void allowsOverwriteWhenExplicitlyReplacing() throws Exception {
        var plan = PointImportService.validate(json("""
                [{"code":"SOC","fc":3,"addr":50,"type":"U16","endian":"AB","scale":1,"offset":0,"unit":"%"}]"""),
                EXISTING, true);
        assertEquals(1, plan.upserts().size());
        assertEquals(50, plan.upserts().get(0).addr());
        assertEquals(0, plan.issues().size());
    }
}
