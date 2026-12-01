package com.pocketbank.shared;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

// 요청마다 추적 ID 를 만들어 로그(MDC)·응답 헤더·500 응답 본문에 같은 값으로 쓴다(레슨 10 사용자 결정: 직접 만든 필터 + MDC)
// 고객이 응답 헤더의 값을 알려 주면 그 요청의 로그를 모두 찾는다. 서비스 간 분산 추적(W3C traceparent)은 레슨 24
// 클라이언트가 보낸 추적 ID 는 받지 않는다. 남이 정한 값이 로그에 섞이면 다른 요청과 겹치거나 로그를 어지럽힐 수 있다
// 가장 먼저 돈다. 뒤 필터·컨트롤러가 남기는 로그에도 찍히게 한다
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
class TraceIdFilter extends OncePerRequestFilter {

    static final String HEADER = "X-Trace-Id";
    static final String MDC_KEY = "traceId";

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String traceId = UUID.randomUUID().toString();
        MDC.put(MDC_KEY, traceId);
        // 본문을 쓰기 전에 단다. 응답이 확정(commit)된 뒤에는 헤더를 붙일 수 없다
        response.setHeader(HEADER, traceId);
        try {
            chain.doFilter(request, response);
        } finally {
            // 스레드는 풀로 돌아가 다른 요청을 처리한다. 지우지 않으면 다음 요청 로그에 이 ID 가 남는다
            MDC.remove(MDC_KEY);
        }
    }
}
