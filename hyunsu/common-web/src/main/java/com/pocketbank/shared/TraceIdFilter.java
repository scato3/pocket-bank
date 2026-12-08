package com.pocketbank.shared;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

// 요청마다 추적 ID 를 만들어 로그(MDC)·응답 헤더·500 응답 본문에 같은 값으로 쓴다
// 공개 API(채널계)는 클라이언트가 보낸 추적 ID 를 받지 않는다. 남이 정한 값이 섞이면 다른 요청 로그와 겹칠 수 있다
// 내부 서비스는 부른 서비스가 넘긴 ID(UUID 형식만)를 이어 써서 서비스를 넘어 한 요청의 로그를 찾는다
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
class TraceIdFilter extends OncePerRequestFilter {

    static final String HEADER = "X-Trace-Id";
    static final String MDC_KEY = "traceId";
    private static final Pattern UUID_FORMAT =
            Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");

    private final boolean trustIncoming;

    TraceIdFilter(@Value("${pocketbank.trace-id.trust-incoming:false}") boolean trustIncoming) {
        this.trustIncoming = trustIncoming;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String incoming = request.getHeader(HEADER);
        String traceId = trustIncoming
                        && incoming != null
                        && UUID_FORMAT.matcher(incoming).matches()
                ? incoming
                : UUID.randomUUID().toString();
        MDC.put(MDC_KEY, traceId);
        response.setHeader(HEADER, traceId);
        try {
            chain.doFilter(request, response);
        } finally {
            // 지우지 않으면 풀로 돌아간 스레드의 다음 요청 로그에 이 ID 가 남는다
            MDC.remove(MDC_KEY);
        }
    }
}
