package io.github.deepyc.power.api;

import io.github.deepyc.power.store.PointImportService;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 点表导入入口：吃 device-onboard-agent 的 {@code *.points.json}。
 *
 * <pre>
 * curl -X POST http://127.0.0.1:8080/api/points/import?dryRun=true -H "Content-Type: application/json" \
 *      --data-binary "@M2-chint-dtsu666.points.json"
 * </pre>
 *
 * <p>dryRun 先看报告（哪些点会因为字节序/类型/地址重叠被拒），确认后再落库。
 */
@RestController
@RequestMapping("/api/points")
public class PointImportController {

    private final PointImportService service;

    public PointImportController(PointImportService service) {
        this.service = service;
    }

    @PostMapping("/import")
    public PointImportService.Report importPoints(@RequestBody JsonNode body,
                                                  @RequestParam(defaultValue = "false") boolean replace,
                                                  @RequestParam(defaultValue = "false") boolean dryRun) {
        return service.importPoints(body, replace, dryRun);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Map<String, Object> badRequest(IllegalArgumentException e) {
        return Map.of("error", e.getMessage());
    }
}
