package io.github.deepyc.power.cache;

import io.github.deepyc.power.domain.Reading;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 实时值走 Redis，历史值走 TDengine —— 这就是面试要讲的边界。 */
@Component
public class RealtimeCache {

    private static final Logger log = LoggerFactory.getLogger(RealtimeCache.class);
    private static final String YC_KEY = "dev:dev01:yc";
    private static final String YX_KEY = "dev:dev01:yx";
    private static final String ONLINE_KEY = "dev:dev01:online";

    private final StringRedisTemplate redis;
    private final ObjectMapper mapper;

    public RealtimeCache(StringRedisTemplate redis, ObjectMapper mapper) {
        this.redis = redis;
        this.mapper = mapper;
    }

    public void put(Reading r) {
        try {
            String key = "YX".equals(r.type()) ? YX_KEY : YC_KEY;
            redis.opsForHash().put(key, r.code(), mapper.writeValueAsString(r));
            redis.opsForValue().set(ONLINE_KEY, String.valueOf(System.currentTimeMillis()));
        } catch (Exception e) {
            log.warn("redis put failed: {}", e.toString());
        }
    }

    public List<Reading> all() {
        List<Reading> out = new ArrayList<>();
        read(YC_KEY, out);
        read(YX_KEY, out);
        return out;
    }

    private void read(String key, List<Reading> out) {
        try {
            Map<Object, Object> entries = redis.opsForHash().entries(key);
            for (Object v : entries.values()) {
                out.add(mapper.readValue(v.toString(), Reading.class));
            }
        } catch (Exception e) {
            log.warn("redis read failed: {}", e.toString());
        }
    }

    /** 点表变更后清掉已不存在的点，避免实时接口返回幽灵数据。 */
    public void prune(Collection<String> codes) {
        Set<String> keep = new HashSet<>(codes);
        for (String key : List.of(YC_KEY, YX_KEY)) {
            try {
                Map<Object, Object> entries = redis.opsForHash().entries(key);
                for (Object field : entries.keySet()) {
                    if (!keep.contains(field.toString())) {
                        redis.opsForHash().delete(key, field);
                    }
                }
            } catch (Exception e) {
                log.warn("redis prune failed: {}", e.toString());
            }
        }
    }

    public boolean online() {
        try {
            return Boolean.TRUE.equals(redis.hasKey(ONLINE_KEY));
        } catch (Exception e) {
            return false;
        }
    }
}
