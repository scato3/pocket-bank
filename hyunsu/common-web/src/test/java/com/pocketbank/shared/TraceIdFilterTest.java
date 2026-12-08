package com.pocketbank.shared;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import jakarta.servlet.FilterChain;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

// 요청이 끝나면(예외여도) MDC 의 추적 ID 를 지우는지 본다. 안 지우면 풀로 돌아간 스레드가 다음 요청 로그에 앞 ID 를 찍는다
class TraceIdFilterTest {

    private final TraceIdFilter filter = new TraceIdFilter(false);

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

    @Test
    void 공개_API는_클라이언트가_보낸_추적_ID를_받지_않는다() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader(TraceIdFilter.HEADER, INCOMING);
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request, response, (req, res) -> {});

        assertThat(response.getHeader(TraceIdFilter.HEADER)).isNotEqualTo(INCOMING);
    }

    @Test
    void 내부_서비스는_부른_서비스의_추적_ID를_이어_쓰고_형식이_틀리면_새로_만든다() throws Exception {
        TraceIdFilter internal = new TraceIdFilter(true);
        AtomicReference<String> duringRequest = new AtomicReference<>();
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader(TraceIdFilter.HEADER, INCOMING);

        internal.doFilter(
                request,
                new MockHttpServletResponse(),
                (req, res) -> duringRequest.set(MDC.get(TraceIdFilter.MDC_KEY)));
        assertThat(duringRequest.get()).isEqualTo(INCOMING);

        MockHttpServletRequest forged = new MockHttpServletRequest();
        forged.addHeader(TraceIdFilter.HEADER, "x\nFAKE LOG LINE");
        MockHttpServletResponse response = new MockHttpServletResponse();
        internal.doFilter(forged, response, (req, res) -> {});
        assertThat(response.getHeader(TraceIdFilter.HEADER)).matches("[0-9a-f-]{36}");
    }

    private static final String INCOMING = "3f1c2f4e-0000-4000-8000-000000000001";
}
