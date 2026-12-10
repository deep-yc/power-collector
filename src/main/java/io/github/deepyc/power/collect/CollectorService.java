package io.github.deepyc.power.collect;

import io.github.deepyc.power.cache.RealtimeCache;
import io.github.deepyc.power.domain.Point;
import io.github.deepyc.power.domain.Quality;
import io.github.deepyc.power.domain.Reading;
import io.github.deepyc.power.store.PointRepository;
import io.github.deepyc.power.store.ReadingStore;
import io.github.deepyc.power.taos.TaosWriter;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 采集：按功能码把连续地址合并成批量读（FC3 最多 100 寄存器、FC2 最多 2000 位），
 * 一次请求回多个点，避免逐点轮询把吞吐卡在几百点/秒。
 * 质量码：链路断 → 全部 STALE；单批失败 → 该批全部 BAD；只有 GOOD 落 TDengine。
 */
@Service
public class CollectorService {

    private static final Logger log = LoggerFactory.getLogger(CollectorService.class);

    private record Batch(int func, int start, int qty, List<Point> points) {
    }

    private final PointRepository pointRepository;
    private final ReadingStore readingStore;
    private final ModbusClient client;
    private final TaosWriter taosWriter;
    private final RealtimeCache cache;
    private final Metrics metrics;
    private final boolean h2Enabled;

    private final Map<String, Reading> latest = new ConcurrentHashMap<>();
    private volatile List<Point> points = List.of();
    private volatile List<Batch> batches = List.of();

    private volatile boolean wasConnected;
    private volatile long lastSuccessTs;

    public CollectorService(PointRepository pointRepository,
                            ReadingStore readingStore,
                            ModbusClient client,
                            TaosWriter taosWriter,
                            RealtimeCache cache,
                            Metrics metrics,
                            @Value("${store.h2-enabled:true}") boolean h2Enabled) {
        this.pointRepository = pointRepository;
        this.readingStore = readingStore;
        this.client = client;
        this.taosWriter = taosWriter;
        this.cache = cache;
        this.metrics = metrics;
        this.h2Enabled = h2Enabled;
    }

    @PostConstruct
    public void loadPoints() {
        reloadPoints();
    }

    public void reloadPoints() {
        points = pointRepository.findAll();
        batches = buildBatches(points);
        cache.prune(points.stream().map(Point::code).toList());
        log.info("loaded {} points in {} batch(es) from point table", points.size(), batches.size());
    }

    private List<Batch> buildBatches(List<Point> all) {
        Map<Integer, List<Point>> byFunc = new LinkedHashMap<>();
        for (Point p : all) {
            if (p.func() < 1 || p.func() > 4) {
                continue; // 遥调点（func=16）只写不读，不进采集轮询
            }
            byFunc.computeIfAbsent(p.func(), k -> new ArrayList<>()).add(p);
        }
        List<Batch> out = new ArrayList<>();
        byFunc.forEach((func, list) -> {
            list.sort(Comparator.comparingInt(Point::addr));
            int maxQty = (func == 1 || func == 2) ? 2000 : 100; // FC3 一次最多 125，保守取 100
            int i = 0;
            while (i < list.size()) {
                int start = list.get(i).addr();
                int end = start + Math.max(1, list.get(i).qty());
                int j = i + 1;
                while (j < list.size()) {
                    Point p = list.get(j);
                    int pEnd = p.addr() + Math.max(1, p.qty());
                    if (p.addr() >= end && pEnd - start <= maxQty && p.addr() - end <= 4) {
                        end = pEnd;
                        j++;
                    } else {
                        break;
                    }
                }
                out.add(new Batch(func, start, end - start, new ArrayList<>(list.subList(i, j))));
                i = j;
            }
        });
        return out;
    }

    @Scheduled(fixedDelayString = "${poll.interval-ms:1000}")
    public void poll() {
        boolean connected = client.isConnected();

        if (wasConnected && !connected) {
            latest.replaceAll((code, r) -> {
                Reading stale = new Reading(r.code(), r.type(), r.raw(), r.val(), Quality.STALE, r.ts());
                cache.put(stale);
                return stale;
            });
            log.warn("link down: {} points marked STALE", latest.size());
        }
        wasConnected = connected;

        if (!connected) {
            return;
        }
        for (Batch b : batches) {
            metrics.dispatch(b.points().size());
            client.read(b.func(), b.start(), b.qty())
                    .thenAccept(resp -> apply(b, resp))
                    .exceptionally(e -> {
                        b.points().forEach(p -> markBad(p, e));
                        return null;
                    });
        }
    }

    private void apply(Batch b, ModbusClient.Resp resp) {
        long ts = System.currentTimeMillis();
        byte[] d = resp.data();
        for (Point p : b.points()) {
            try {
                Reading r = decode(p, b.start(), d, ts);
                latest.put(p.code(), r);
                if (h2Enabled) {
                    readingStore.save(r);
                }
                taosWriter.enqueue(r);
                cache.put(r);
                metrics.complete();
                lastSuccessTs = ts;
            } catch (RuntimeException e) {
                markBad(p, e);
            }
        }
    }

    private Reading decode(Point p, int base, byte[] d, long ts) {
        boolean bitType = p.func() == 1 || p.func() == 2;
        if (bitType) {
            int bit = p.addr() - base;
            int b0 = bit(d, bit);
            if (p.qty() >= 2) {
                int b1 = bit(d, bit + 1);
                int state = (b0 << 1) | b1;
                return new Reading(p.code(), p.type(), state, state, Quality.GOOD, ts);
            }
            return new Reading(p.code(), p.type(), b0, b0, Quality.GOOD, ts);
        }

        int off = (p.addr() - base) * 2;
        long raw;
        switch (p.rawType()) {
            case "u16" -> raw = u16(d, off);
            case "s16" -> raw = (short) u16(d, off);
            case "u32" -> raw = ((long) u16(d, off) << 16) | u16(d, off + 2);
            case "f32" -> {
                int bits = (u16(d, off) << 16) | u16(d, off + 2);
                return new Reading(p.code(), p.type(), 0, Float.intBitsToFloat(bits), Quality.GOOD, ts);
            }
            default -> throw new IllegalArgumentException("unsupported rawType: " + p.rawType());
        }
        double val = p.scale() * raw + p.offset();
        return new Reading(p.code(), p.type(), raw, val, Quality.GOOD, ts);
    }

    private static int bit(byte[] d, int idx) {
        int byteIdx = idx >> 3;
        if (byteIdx >= d.length) {
            throw new IllegalArgumentException("bit index out of range: " + idx);
        }
        return (d[byteIdx] >> (idx & 7)) & 1;
    }

    private static int u16(byte[] b, int off) {
        if (off + 1 >= b.length) {
            throw new IllegalArgumentException("register index out of range: " + off);
        }
        return ((b[off] & 0xFF) << 8) | (b[off + 1] & 0xFF);
    }

    private void markBad(Point p, Throwable e) {
        metrics.fail();
        Reading previous = latest.get(p.code());
        long raw = previous == null ? 0 : previous.raw();
        Reading bad = new Reading(p.code(), p.type(), raw, 0, Quality.BAD, System.currentTimeMillis());
        latest.put(p.code(), bad);
        cache.put(bad);
        log.debug("point {} marked BAD: {}", p.code(), e.toString());
    }

    /**
     * 采集之外的数据注入口：控制通道回读到的遥调值走同一条存储链路，
     * 这样「设点是什么」和「测点是多少」在大屏、Redis、时序库里是同一套语义。
     */
    public void publish(Reading r) {
        latest.put(r.code(), r);
        if (h2Enabled) {
            readingStore.save(r);
        }
        taosWriter.enqueue(r);
        cache.put(r);
    }

    public Reading reading(String code) {
        return latest.get(code);
    }

    public Collection<Reading> latest() {
        return latest.values();
    }

    public List<Point> points() {
        return points;
    }

    public Point point(String code) {
        return points.stream().filter(p -> p.code().equalsIgnoreCase(code)).findFirst().orElse(null);
    }

    public boolean connected() {
        return client.isConnected();
    }

    public long lastSuccessTs() {
        return lastSuccessTs;
    }
}
