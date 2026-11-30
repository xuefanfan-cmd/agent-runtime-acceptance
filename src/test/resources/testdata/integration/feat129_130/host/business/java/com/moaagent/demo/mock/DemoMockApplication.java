/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.demo.mock;

import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;

import java.util.Arrays;

/**
 * Standalone mock process, with no model or MOA Skill bootstrap.
 *
 * @since 2026-01-01
 */
@SpringBootApplication
public class DemoMockApplication {
    /**
     * Starts the Spring Boot mock application.
     *
     * @param args the args input
     */
    public static void main(String[] args) {
        SpringApplication.run(DemoMockApplication.class, args);
    }

    @Bean
    static BeanFactoryPostProcessor mockRoleGuard(Environment environment) {
        return beanFactory -> {
            String[] active = environment.getActiveProfiles();
            String[] roles = active.length == 0 ? environment.getDefaultProfiles() : active;
            if (!Arrays.equals(roles, new String[] {"mock"})) {
                throw new IllegalStateException("Standalone Mock only supports profile mock");
            }
        };
    }
}
