package com.pocketbank.shared;

import jakarta.servlet.Filter;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
class SentryConfig {

    // Sentry 자동 설정의 SentryTracingFilter 는 추적이 꺼져 있어도 클라이언트의 sentry-trace·baggage 헤더를 이어받는다.
    // 그 값(sentry-user_id 등 아무 값)이 봉투 헤더에 실리는데, 봉투 헤더는 beforeSend 를 지나지 않아 정제할 수 없다
    // (확인: SentryTracingFilter.doFilterInternal, SentryClient.getTraceContext, SentryReportingTest)
    // 자동 설정은 이 이름의 빈이 없을 때만 필터를 만든다(@ConditionalOnMissingBean(name = "sentryTracingFilter")). 같은 이름으로 막고 끈다
    // 대가: 요청마다 새 Sentry trace 를 시작하던 곳도 이 필터라, 모든 이벤트의 Sentry trace_id 가 프로세스 동안 같다(확인: Scope 복사 생성자).
    // 요청과 이벤트는 Sentry trace_id 가 아니라 traceId 태그(응답 X-Trace-Id·로그와 같은 값)로 잇는다
    @Bean
    FilterRegistrationBean<Filter> sentryTracingFilter() {
        FilterRegistrationBean<Filter> registration =
                new FilterRegistrationBean<>((request, response, chain) -> chain.doFilter(request, response));
        registration.setEnabled(false);
        return registration;
    }
}
