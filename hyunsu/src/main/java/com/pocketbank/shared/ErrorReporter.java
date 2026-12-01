package com.pocketbank.shared;

import io.sentry.IScopes;
import io.sentry.ScopesAdapter;
import org.springframework.stereotype.Component;

// 오류 추적 서비스(Sentry)로 보내는 창구. 무엇을 보낼지는 이 클래스를 부르는 코드가 정한다
@Component
public class ErrorReporter {

    static final String TRACE_ID_TAG = "traceId";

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
    // 보내다 실패해도 SDK 가 예외를 삼켜 오류 응답은 그대로 나간다(확인: Scopes.captureExceptionInternal)
    public void reportHttpUnexpected(Throwable error, String traceId) {
        scopes.captureException(error, scope -> scope.setTag(TRACE_ID_TAG, traceId));
    }
}
