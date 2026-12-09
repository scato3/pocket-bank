package com.pocketbank.channel.client;

import com.pocketbank.shared.ErrorReporter;
import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.bulkhead.BulkheadRegistry;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.sentry.SentryLevel;
import java.util.Arrays;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

// 계정계·대외계를 따로 둔다. 시간 상한·서킷·동시 호출 상한이 서비스마다 따로라 한쪽 장애가 다른 쪽 호출을 막지 않는다
// 서킷·상한 값은 application.yml 의 resilience4j.*.instances.<이름>
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(DownstreamProperties.class)
class DownstreamClients {

    static final String ACCOUNT_SERVICE = "account-service";
    static final String INTERBANK_SERVICE = "interbank-service";

    private static final Logger log = LoggerFactory.getLogger(DownstreamClients.class);

    @Bean
    AccountServiceClient accountServiceClient(
            DownstreamProperties properties,
            CircuitBreakerRegistry circuitBreakers,
            BulkheadRegistry bulkheads,
            ErrorReporter errorReporter) {
        return new AccountServiceClient(
                properties.accountService(),
                watched(circuitBreakers.circuitBreaker(ACCOUNT_SERVICE), errorReporter),
                bulkheads.bulkhead(ACCOUNT_SERVICE));
    }

    @Bean
    InterbankServiceClient interbankServiceClient(
            DownstreamProperties properties,
            CircuitBreakerRegistry circuitBreakers,
            BulkheadRegistry bulkheads,
            ErrorReporter errorReporter) {
        return new InterbankServiceClient(
                properties.interbankService(),
                watched(circuitBreakers.circuitBreaker(INTERBANK_SERVICE), errorReporter),
                bulkheads.bulkhead(INTERBANK_SERVICE));
    }

    // 서킷이 열리면 그 서비스로 가는 고객 요청이 모두 503 이다. 정상에서 열릴 때 한 번 알리고, 상태가 바뀔 때마다 로그를 남긴다
    // 함정: 시험 호출이 실패해 다시 열리는 것(HALF_OPEN → OPEN)까지 알리면 장애 내내 대기 시간마다 알림이 간다
    private static CircuitBreaker watched(CircuitBreaker circuitBreaker, ErrorReporter errorReporter) {
        circuitBreaker.getEventPublisher().onStateTransition(event -> {
            String service = event.getCircuitBreakerName();
            log.warn("downstream circuit {} service={}", event.getStateTransition(), service);
            if (event.getStateTransition() == CircuitBreaker.StateTransition.CLOSED_TO_OPEN) {
                errorReporter.reportAlert(
                        "downstream circuit opened",
                        SentryLevel.ERROR,
                        "downstream-circuit-open:" + service,
                        Map.of("service", service));
            }
        });
        return circuitBreaker;
    }

    // 함정: 상한 합이 요청 스레드 수 이상이면 두 서비스가 함께 느릴 때(계정계가 느리면 대외계도 느리다) 요청 스레드가 다 찬다
    // 그러면 거절할 스레드도 없어 모든 API 가 기다린다. 설정이 어긋나면 앱을 띄우지 않는다
    @Bean
    SmartInitializingSingleton requireRequestThreadHeadroom(
            BulkheadRegistry bulkheads, @Value("${server.tomcat.threads.max:200}") int requestThreads) {
        return () -> requireHeadroom(
                requestThreads, bulkheads.bulkhead(ACCOUNT_SERVICE), bulkheads.bulkhead(INTERBANK_SERVICE));
    }

    static void requireHeadroom(int requestThreads, Bulkhead... bulkheads) {
        int limits = Arrays.stream(bulkheads)
                .mapToInt(b -> b.getBulkheadConfig().getMaxConcurrentCalls())
                .sum();
        if (limits >= requestThreads) {
            throw new IllegalStateException("downstream bulkhead limits (" + limits
                    + ") must be less than request threads (" + requestThreads + ")");
        }
    }
}
