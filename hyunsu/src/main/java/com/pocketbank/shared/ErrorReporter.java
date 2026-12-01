package com.pocketbank.shared;

import io.sentry.IScopes;
import io.sentry.ScopesAdapter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

// 오류 추적 서비스(Sentry)로 보내는 단 하나의 길. 무엇을 보낼지는 이 클래스를 부르는 코드가 정하고, 보낸 곳을 report_source 태그로 남긴다
@Component
public class ErrorReporter {

    private static final Logger log = LoggerFactory.getLogger(ErrorReporter.class);

    static final String TRACE_ID_TAG = "traceId";
    static final String SOURCE_TAG = "report_source";

    enum Source {
        HTTP_UNEXPECTED("http_unexpected");

        private final String tag;

        Source(String tag) {
            this.tag = tag;
        }

        String tag() {
            return tag;
        }
    }

    static boolean isKnownSource(String tag) {
        for (Source source : Source.values()) {
            if (source.tag.equals(tag)) {
                return true;
            }
        }
        return false;
    }

    private final IScopes scopes;

    // Sentry 자동 설정이 만드는 IScopes 빈도 같은 ScopesAdapter 다(확인: sentry-spring-boot-4 SentryAutoConfiguration).
    // 직접 쓰면 Sentry 자동 설정이 없는 슬라이스 테스트(@WebMvcTest)에서도 빈을 만들 수 있다
    public ErrorReporter() {
        this(ScopesAdapter.getInstance());
    }

    ErrorReporter(IScopes scopes) {
        this.scopes = scopes;
    }

    // traceId 는 응답에 실은 값을 그대로 받는다. MDC 에서 다시 읽으면 필터를 거치지 않은 호출에서 응답과 태그가 어긋난다
    public void reportHttpUnexpected(Throwable error, String traceId) {
        capture(Source.HTTP_UNEXPECTED, error, traceId);
    }

    private void capture(Source source, Throwable error, String traceId) {
        // SDK 는 captureException 안의 예외를 삼키지만(확인: Scopes.captureExceptionInternal) 그 밖의 실패도 호출한 쪽을 막지 않게 한다
        try {
            scopes.captureException(error, scope -> {
                scope.setTag(TRACE_ID_TAG, traceId);
                scope.setTag(SOURCE_TAG, source.tag());
            });
        } catch (RuntimeException e) {
            log.warn(
                    "failed to report error traceId={} cause={}",
                    traceId,
                    e.getClass().getSimpleName());
        }
    }
}
