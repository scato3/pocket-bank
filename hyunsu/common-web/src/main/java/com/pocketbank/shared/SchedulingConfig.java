package com.pocketbank.shared;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.task.ThreadPoolTaskSchedulerCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

// 예약 작업(대사 등)을 켠다
@Configuration(proxyBeanMethods = false)
@EnableScheduling
class SchedulingConfig {

    private static final Logger log = LoggerFactory.getLogger(SchedulingConfig.class);

    // 함정: 기본 처리기는 예약 작업의 예외를 로그만 남기고 삼킨다. 그대로 두면 대사가 실패해도 아무도 모른다
    @Bean
    ThreadPoolTaskSchedulerCustomizer reportScheduledTaskFailures(ErrorReporter errorReporter) {
        return scheduler -> scheduler.setErrorHandler(error -> {
            log.error("scheduled task failed", error);
            errorReporter.reportUnexpected(error);
        });
    }
}
