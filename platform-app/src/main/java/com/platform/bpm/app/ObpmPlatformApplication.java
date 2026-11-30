package com.platform.bpm.app;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication(scanBasePackages = "com.platform.bpm")
@EnableJpaRepositories(basePackages = "com.platform.bpm.core.repo")
@EntityScan(basePackages = "com.platform.bpm.core.entity")
@EnableScheduling
public class ObpmPlatformApplication {

    public static void main(String[] args) {
        SpringApplication.run(ObpmPlatformApplication.class, args);
    }
}
