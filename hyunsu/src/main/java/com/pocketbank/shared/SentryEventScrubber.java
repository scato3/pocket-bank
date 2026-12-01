package com.pocketbank.shared;

import io.sentry.Hint;
import io.sentry.SentryEvent;
import io.sentry.SentryOptions;
import io.sentry.protocol.Request;
import io.sentry.protocol.SentryTransaction;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.servlet.HandlerMapping;

// Sentry 로 나가기 직전의 정제. send-default-pii 를 꺼도 URL 전체(경로의 계좌번호)·쿼리·민감 목록 밖의 헤더·
// 예외 메시지가 실리고, 환경변수로 Breadcrumb·추적을 켜면 요청 URI 가 실린다(재현: docs/changes/10-validation-errors-7.md)
// 실제로 실린 것만 막는다(검토: docs/changes/10-sentry-review.md)
@Component
class SentryEventScrubber implements SentryOptions.BeforeSendCallback, SentryOptions.BeforeSendTransactionCallback {

    @Override
    public SentryEvent execute(SentryEvent event, Hint hint) {
        // 예외 종류와 스택만 남긴다. 메시지는 SQL 오류의 "Key (account_number)=(...)"처럼 입력값을 담는다. 전체 내용은 traceId 로 로그에서 본다
        if (event.getExceptions() != null) {
            event.getExceptions().forEach(exception -> exception.setValue(null));
        }
        // yml 의 max-breadcrumbs: 0 은 환경변수(SENTRY_MAX_BREADCRUMBS)로 덮인다. 켜지면 요청마다 URI 가 쌓인다
        event.setBreadcrumbs(null);
        HttpServletRequest current = currentRequest();
        if (current == null) {
            event.setRequest(null);
            event.setTransaction(null);
            return event;
        }
        // 경로 패턴(/api/accounts/{accountNumber}/deposits)만. 어느 API 인지는 알고 계좌번호는 남지 않는다
        String pattern = (String) current.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        Request request = new Request();
        request.setMethod(current.getMethod());
        request.setUrl(pattern);
        event.setRequest(request);
        // 패턴이 없을 때 비우지 않으면 SDK 가 실제 URI(계좌번호)로 이름을 짓는다(확인: sentry-spring-7 SpringServletTransactionNameProvider)
        event.setTransaction(pattern == null ? null : current.getMethod() + " " + pattern);
        return event;
    }

    // 성능 추적(트랜잭션)은 보내지 않는다. 트랜잭션은 beforeSend 를 지나지 않고 전체 URL·헤더를 싣는데,
    // yml 에서 꺼 둔 추적도 환경변수(SENTRY_TRACES_SAMPLE_RATE) 하나로 켜진다
    @Override
    public SentryTransaction execute(SentryTransaction transaction, Hint hint) {
        return null;
    }

    private static HttpServletRequest currentRequest() {
        return RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes
                ? attributes.getRequest()
                : null;
    }
}
