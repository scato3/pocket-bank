package com.pocketbank.shared;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import jakarta.servlet.FilterChain;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

// 요청이 끝나면(예외로 끝나도) 추적 ID 를 MDC 에서 지우는지 본다. 스레드는 풀로 돌아가 다음 요청을 처리한다
// 지우지 않으면 다음 요청의 로그(필터를 거치기 전 로그 등)에 앞 요청의 ID 가 찍힌다
class TraceIdFilterTest {

    private final TraceIdFilter filter = new TraceIdFilter();

    @Test
    void 처리_중에는_MDC와_응답_헤더에_같은_ID가_있고_끝나면_MDC에서_지운다() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicReference<String> duringRequest = new AtomicReference<>();
        FilterChain chain = (req, res) -> duringRequest.set(MDC.get(TraceIdFilter.MDC_KEY));

        filter.doFilter(new MockHttpServletRequest(), response, chain);

        assertThat(duringRequest.get()).isNotBlank().isEqualTo(response.getHeader(TraceIdFilter.HEADER));
        assertThat(MDC.get(TraceIdFilter.MDC_KEY)).isNull();
    }

    @Test
    void 예외로_끝나도_MDC에서_지운다() {
        FilterChain chain = (req, res) -> {
            throw new IllegalStateException("boom");
        };

        assertThatThrownBy(() -> filter.doFilter(new MockHttpServletRequest(), new MockHttpServletResponse(), chain))
                .isInstanceOf(IllegalStateException.class);
        assertThat(MDC.get(TraceIdFilter.MDC_KEY)).isNull();
    }
}
