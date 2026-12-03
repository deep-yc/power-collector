package io.github.deepyc.power;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class PowerCollectorApplication {
    public static void main(String[] args) {
        SpringApplication.run(PowerCollectorApplication.class, args);
    }
}
