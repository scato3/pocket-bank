package com.pocketbank.shared;

import io.sentry.Hint;
import io.sentry.SentryEvent;
import io.sentry.SentryLogEvent;
import io.sentry.SentryMetricsEvent;
import io.sentry.SentryOptions;
import io.sentry.SpanContext;
import io.sentry.protocol.Mechanism;
import io.sentry.protocol.Request;
import io.sentry.protocol.SentryException;
import io.sentry.protocol.SentryStackFrame;
import io.sentry.protocol.SentryTransaction;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.servlet.HandlerMapping;

// Sentry 로 나가기 직전의 마지막 관문. ErrorReporter 가 보낸 것만 보내고, 그 안에서도 남길 값만 고른다
// send-default-pii 를 꺼도 URL 전체(경로의 계좌번호)·쿼리·민감 목록 밖의 헤더·예외 메시지·Breadcrumb 의 URI 가 실리고,
// 누가 scope 에 넣은 태그·extra·contexts 도 그대로 실린다(확인: SentryReportingTest)
// yml 의 max-breadcrumbs: 0 과 추적 꺼짐은 환경변수(SENTRY_MAX_BREADCRUMBS, SENTRY_TRACES_SAMPLE_RATE)로 덮인다. 그래도 여기서 막는다
@Component
class SentryEventScrubber
        implements SentryOptions.BeforeSendCallback,
                SentryOptions.BeforeSendTransactionCallback,
                SentryOptions.Logs.BeforeSendLogCallback,
                SentryOptions.Metrics.BeforeSendMetricCallback {

    private static final Logger log = LoggerFactory.getLogger(SentryEventScrubber.class);

    private static final Set<String> ALLOWED_TAGS = Set.of(ErrorReporter.TRACE_ID_TAG, ErrorReporter.SOURCE_TAG);
    // runtime 은 자바 버전. trace 는 아래에서 ID·op 만 남겨 다시 만든다
    private static final Set<String> ALLOWED_CONTEXTS = Set.of("runtime", "trace");

    @Override
    public SentryEvent execute(SentryEvent event, Hint hint) {
        // 출처가 없는 이벤트는 SDK 가 스스로 모은 것이다(자동 수집기, 다른 라이브러리의 captureException)
        if (!ErrorReporter.isKnownSource(event.getTag(ErrorReporter.SOURCE_TAG))) {
            return null;
        }
        // 정제하다 실패하면 원본을 보내지 않는다. 예외를 던져도 SDK 가 버리지만(확인: SentryClient.executeBeforeSend) 기대지 않는다
        try {
            scrub(event);
            // 첨부는 beforeSend 뒤에 봉투에 실려 따로 거를 곳이 없다(확인: SentryClient.captureEvent)
            hint.clearAttachments();
            return event;
        } catch (RuntimeException e) {
            log.warn(
                    "dropped Sentry event: scrubbing failed cause={}",
                    e.getClass().getSimpleName());
            return null;
        }
    }

    // 성능 추적(트랜잭션)은 보내지 않는다. 트랜잭션은 beforeSend 를 지나지 않고 전체 URL·헤더를 싣는다
    @Override
    public SentryTransaction execute(SentryTransaction transaction, Hint hint) {
        return null;
    }

    // 로그·메트릭도 보내지 않는다. Sentry.logger()·Sentry.metrics() 를 직접 부르면 기본 설정에서도 나간다
    // (확인: LoggerApi.captureLog 는 SDK 가 켜졌는지만 본다, SentryOptions.Metrics 기본 켜짐)
    @Override
    public SentryLogEvent execute(SentryLogEvent event) {
        return null;
    }

    @Override
    public SentryMetricsEvent execute(SentryMetricsEvent metric, Hint hint) {
        return null;
    }

    private static void scrub(SentryEvent event) {
        Map<String, String> tags = new HashMap<>(event.getTags() == null ? Map.of() : event.getTags());
        tags.keySet().retainAll(ALLOWED_TAGS);
        event.setTags(tags);
        for (String key : Collections.list(event.getContexts().keys())) {
            if (!ALLOWED_CONTEXTS.contains(key)) {
                event.getContexts().remove(key);
            }
        }
        // 추적이 켜지면 span 의 description(외부 호출의 전체 URL)·data·tags 가 이 문맥에 실린다(확인: SpanContext 직렬화)
        SpanContext trace = event.getContexts().getTrace();
        if (trace != null) {
            event.getContexts()
                    .setTrace(new SpanContext(
                            trace.getTraceId(),
                            trace.getSpanId(),
                            trace.getOperation(),
                            trace.getParentSpanId(),
                            null));
        }
        // 직접 쓰는 문구·임의 값을 담는 칸. ErrorReporter 는 쓰지 않는다
        event.setMessage(null);
        event.setExtras(null);
        event.setFingerprints(null);
        event.setLogger(null);
        event.setModules(null);
        event.setThreads(null);
        event.setDebugMeta(null);
        event.setBreadcrumbs(null);
        event.setUser(null);
        if (event.getExceptions() != null) {
            event.getExceptions().forEach(SentryEventScrubber::scrubException);
        }
        scrubRequest(event);
    }

    // 예외 종류·스택 위치(함수·줄 번호)만 남긴다. 메시지는 SQL 오류의 "Key (account_number)=(...)"처럼 입력값을 담는다
    // 전체 내용은 traceId 로 로그에서 본다. 프레임의 지역 변수·소스 줄은 지금 Java SDK 가 채우지 않는다(확인: 호출하는 곳 없음)
    private static void scrubException(SentryException exception) {
        exception.setValue(null);
        Mechanism mechanism = exception.getMechanism();
        if (mechanism != null) {
            mechanism.setDescription(null);
            mechanism.setHelpLink(null);
            mechanism.setData(null);
            mechanism.setMeta(null);
        }
        if (exception.getStacktrace() != null && exception.getStacktrace().getFrames() != null) {
            for (SentryStackFrame frame : exception.getStacktrace().getFrames()) {
                frame.setVars(null);
                frame.setContextLine(null);
                frame.setPreContext(null);
                frame.setPostContext(null);
            }
        }
    }

    private static void scrubRequest(SentryEvent event) {
        HttpServletRequest current = currentRequest();
        if (current == null) {
            // 요청 밖에서 남은 요청 정보·트랜잭션 이름은 출처를 알 수 없다
            event.setRequest(null);
            event.setTransaction(null);
            return;
        }
        // 경로 패턴(/api/accounts/{accountNumber}/deposits)만. 어느 API 인지는 알고 계좌번호는 남지 않는다
        String pattern = (String) current.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        Request request = new Request();
        request.setMethod(current.getMethod());
        request.setUrl(pattern);
        event.setRequest(request);
        // 패턴이 없을 때 비우지 않으면 SDK 가 실제 URI(계좌번호)로 이름을 짓는다(확인: sentry-spring-7 SpringServletTransactionNameProvider)
        event.setTransaction(pattern == null ? null : current.getMethod() + " " + pattern);
    }

    private static HttpServletRequest currentRequest() {
        return RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes
                ? attributes.getRequest()
                : null;
    }
}
