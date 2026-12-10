package com.sanctions.api;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication(scanBasePackages = "com.sanctions")
@EnableScheduling
@EnableAsync
public class SanctionsApiApplication {

    public static void main(String[] args) {
        SpringApplication.run(SanctionsApiApplication.class, args);
    }
}
