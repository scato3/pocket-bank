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

// Sentry 로 나가기 직전의 마지막 관문. 처리기의 captureException 뿐 아니라 SDK 가 스스로 잡는 이벤트(죽은 스레드의 예외 등)도 지난다
// send-default-pii 를 꺼도 URL 전체(경로의 계좌번호)·쿼리·민감 목록 밖의 헤더·예외 메시지·Breadcrumb 의 URI 가 실린다(확인: SentryReportingTest)
// 요청 정보는 남길 것만 고른다(레슨 10 ④ 사용자 결정). message·extra·contexts·tags 는 그대로 지나가니, 직접 쓰는 문구에 입력값을 넣지 않는다
// yml 의 max-breadcrumbs: 0 과 추적 꺼짐은 환경변수(SENTRY_MAX_BREADCRUMBS, SENTRY_TRACES_SAMPLE_RATE)로 덮인다. 그래도 여기서 막는다
@Component
class SentryEventScrubber implements SentryOptions.BeforeSendCallback, SentryOptions.BeforeSendTransactionCallback {

    @Override
    public SentryEvent execute(SentryEvent event, Hint hint) {
        // 예외 종류와 스택만 남긴다. 메시지는 SQL 오류의 "Key (account_number)=(...)"처럼 입력값을 담는다. 전체 내용은 traceId 로 로그에서 본다
        if (event.getExceptions() != null) {
            event.getExceptions().forEach(exception -> exception.setValue(null));
        }
        HttpServletRequest current = currentRequest();
        if (current == null) {
            event.setRequest(null);
        } else {
            // 경로 패턴(/api/accounts/{accountNumber}/deposits)만. 어느 API 인지는 알고 계좌번호는 남지 않는다
            String pattern = (String) current.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
            Request request = new Request();
            request.setMethod(current.getMethod());
            request.setUrl(pattern);
            event.setRequest(request);
            // 패턴이 없을 때 비우지 않으면 SDK 가 실제 URI(계좌번호)로 이름을 짓는다(확인: sentry-spring-7 SpringServletTransactionNameProvider)
            event.setTransaction(pattern == null ? null : current.getMethod() + " " + pattern);
        }
        event.setBreadcrumbs(null);
        event.setUser(null);
        return event;
    }

    // 성능 추적(트랜잭션)은 보내지 않는다. 예상 못 한 오류만 보낸다(사용자 결정). 트랜잭션은 beforeSend 를 지나지 않고 전체 URL·헤더를 싣는다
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
