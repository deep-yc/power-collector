package io.github.deepyc.power.taos;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;

/** TDengine REST 客户端（taosAdapter :6041），避免额外 JDBC 依赖。 */
@Component
public class TaosClient {

    private static final Logger log = LoggerFactory.getLogger(TaosClient.class);

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .build();
    private final ObjectMapper mapper;
    private final String url;
    private final String auth;

    public TaosClient(ObjectMapper mapper,
                      @Value("${taos.url:http://127.0.0.1:6041/rest/sql}") String url,
                      @Value("${taos.user:root}") String user,
                      @Value("${taos.password:taosdata}") String password) {
        this.mapper = mapper;
        this.url = url;
        this.auth = "Basic " + Base64.getEncoder()
                .encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8));
    }

    /** 返回 null 表示执行失败（网络/语法），调用方自行降级。 */
    public JsonNode exec(String sql) {
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .header("Authorization", auth)
                    .header("Content-Type", "text/plain; charset=utf-8")
                    .timeout(Duration.ofSeconds(5))
                    .POST(HttpRequest.BodyPublishers.ofString(sql, StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            JsonNode node = mapper.readTree(resp.body());
            if (node.path("code").asInt(-1) != 0) {
                log.warn("taos error [{}]: {} | sql={}", node.path("code").asInt(),
                        node.path("desc").asText(), sql);
            }
            return node;
        } catch (Exception e) {
            log.warn("taos exec failed: {}", e.toString());
            return null;
        }
    }
}
