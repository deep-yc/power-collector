package io.github.deepyc.power.api;

import io.github.deepyc.power.sim.ModbusSimulator;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.Map;

/** 仅用于演示：拔网线/插回、人工置值触发告警。 */
@RestController
@RequestMapping("/api/sim")
public class SimControlController {

    private final ModbusSimulator simulator;

    public SimControlController(ModbusSimulator simulator) {
        this.simulator = simulator;
    }

    @PostMapping("/stop")
    public Map<String, Object> stop() throws IOException {
        simulator.stopServer();
        return Map.of("running", false);
    }

    @PostMapping("/start")
    public Map<String, Object> start() throws IOException {
        simulator.startServer();
        return Map.of("running", true);
    }

    /** 人工置寄存器值并冻结随机刷新，例如 addr=0&value=2500 让 Ua 变成 250V。 */
    @PostMapping("/set")
    public Map<String, Object> set(@RequestParam int addr, @RequestParam int value) {
        simulator.setRegister(addr, value);
        return Map.of("addr", addr, "value", value, "auto", false);
    }

    /** 恢复随机刷新。 */
    @PostMapping("/auto")
    public Map<String, Object> auto() {
        simulator.auto();
        return Map.of("auto", true);
    }

    @GetMapping("/status")
    public Map<String, Object> status() {
        return Map.of("running", simulator.isRunning());
    }
}
