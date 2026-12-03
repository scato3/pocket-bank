package com.pocketbank.shared;

import io.sentry.Hint;
import io.sentry.SentryEvent;
import io.sentry.SentryOptions;
import io.sentry.protocol.Request;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.servlet.HandlerMapping;

// Sentry 로 나가기 직전의 정제. send-default-pii 를 꺼도 URL(경로의 계좌번호)·쿼리·헤더·예외 메시지가 실린다
@Component
class SentryEventScrubber implements SentryOptions.BeforeSendCallback {

    @Override
    public SentryEvent execute(SentryEvent event, Hint hint) {
        // 예외 종류와 스택만 남긴다. 메시지는 SQL 오류의 "Key (account_number)=(...)"처럼 입력값을 담는다
        if (event.getExceptions() != null) {
            event.getExceptions().forEach(exception -> exception.setValue(null));
        }
        HttpServletRequest current = currentRequest();
        if (current == null) {
            event.setRequest(null);
            event.setTransaction(null);
            return event;
        }
        // 경로 패턴(/api/accounts/{accountNumber}/deposits)만 남겨 계좌번호가 나가지 않게 한다
        String pattern = (String) current.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        Request request = new Request();
        request.setMethod(current.getMethod());
        request.setUrl(pattern);
        event.setRequest(request);
        // 패턴이 없을 때 비우지 않으면 SDK 가 실제 URI(계좌번호)로 이름을 짓는다
        event.setTransaction(pattern == null ? null : current.getMethod() + " " + pattern);
        return event;
    }

    private static HttpServletRequest currentRequest() {
        return RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes
                ? attributes.getRequest()
                : null;
    }
}
