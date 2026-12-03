package com.pocketbank.shared;

import io.sentry.IScopes;
import io.sentry.ScopesAdapter;
import org.springframework.stereotype.Component;

// 오류 추적 서비스(Sentry)로 보내는 창구
@Component
public class ErrorReporter {

    static final String TRACE_ID_TAG = "traceId";

    private final IScopes scopes;

    // 자동 설정의 IScopes 빈도 같은 ScopesAdapter 다. 직접 쓰면 슬라이스 테스트(@WebMvcTest)에서도 빈을 만든다
    public ErrorReporter() {
        this(ScopesAdapter.getInstance());
    }

    ErrorReporter(IScopes scopes) {
        this.scopes = scopes;
    }

    // traceId 는 응답에 실은 값을 그대로 받는다. MDC 에서 다시 읽으면 응답과 태그가 어긋날 수 있다
    public void reportHttpUnexpected(Throwable error, String traceId) {
        scopes.captureException(error, scope -> scope.setTag(TRACE_ID_TAG, traceId));
    }
}
