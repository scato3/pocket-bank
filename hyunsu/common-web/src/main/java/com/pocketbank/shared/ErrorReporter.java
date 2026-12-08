package com.pocketbank.shared;

import io.sentry.IScopes;
import io.sentry.ScopesAdapter;
import io.sentry.SentryLevel;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

// 오류 추적 서비스(Sentry)로 보내는 창구. 업무 알림(대사 불일치 등)은 서비스마다 이 위에 만든다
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

    // 요청 밖(예약 작업 등)
    public void reportUnexpected(Throwable error) {
        scopes.captureException(error);
    }

    // 예외가 아닌 업무 알림. fingerprint 를 고정해 같은 종류를 한 이슈에 쌓는다
    // 함정: 태그에 계좌번호 같은 개인정보를 넣지 않는다. 건수·날짜만 넣고 어느 건인지는 로그에 내부 id 로 남긴다
    public void reportAlert(String message, SentryLevel level, String fingerprint, Map<String, String> tags) {
        scopes.captureMessage(message, level, scope -> {
            tags.forEach(scope::setTag);
            scope.setFingerprint(List.of(fingerprint));
        });
    }
}
