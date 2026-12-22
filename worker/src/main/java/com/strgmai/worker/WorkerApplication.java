package com.strgmai.worker;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/**
 * The program on each worker that starts, stops and lists its inference servers when its DECK server asks
 * (worker.yaml).
 */
@SpringBootApplication
@ConfigurationPropertiesScan
public class WorkerApplication {
    public static void main(final String[] args) {
        SpringApplication.run(WorkerApplication.class, args);
    }
}
