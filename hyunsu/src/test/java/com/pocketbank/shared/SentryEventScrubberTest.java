package com.pocketbank.shared;

import static org.assertj.core.api.Assertions.assertThat;

import io.sentry.Attachment;
import io.sentry.Hint;
import io.sentry.SentryEvent;
import io.sentry.SentryLogEvent;
import io.sentry.SentryLogLevel;
import io.sentry.SentryMetricsEvent;
import io.sentry.SpanContext;
import io.sentry.protocol.Mechanism;
import io.sentry.protocol.Message;
import io.sentry.protocol.Request;
import io.sentry.protocol.SentryException;
import io.sentry.protocol.SentryId;
import io.sentry.protocol.SentryRuntime;
import io.sentry.protocol.SentryStackFrame;
import io.sentry.protocol.SentryStackTrace;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

// 전역 SDK 를 쓰지 않고 이벤트 객체만 다룬다. 요청 스레드가 아니라 HTTP 요청 문맥이 없는 경우다
class SentryEventScrubberTest {

    static final String SECRET = "100-24681357";

    final SentryEventScrubber scrubber = new SentryEventScrubber();

    @Test
    void 보고_출처가_없거나_모르는_이벤트는_버린다() {
        // SDK 가 스스로 모은 이벤트(자동 수집기, 죽은 스레드의 예외)에는 출처 태그가 없다
        assertThat(scrubber.execute(new SentryEvent(), new Hint())).isNull();

        SentryEvent unknown = new SentryEvent();
        unknown.setTag(ErrorReporter.SOURCE_TAG, "batch");
        assertThat(scrubber.execute(unknown, new Hint())).isNull();
    }

    @Test
    void 허용한_태그와_문맥만_남기고_자유_칸은_지운다() {
        SentryEvent event = reported();
        event.setTag("customer", SECRET);
        event.setExtra("memo", SECRET);
        Message message = new Message();
        message.setFormatted("account " + SECRET);
        event.setMessage(message);
        event.getContexts().put("customer", Map.of("account", SECRET));
        event.getContexts().put("runtime", new SentryRuntime());
        event.getContexts().put("os", Map.of("name", SECRET));
        event.setFingerprints(List.of(SECRET));
        event.setLogger(SECRET);

        SentryEvent result = scrubber.execute(event, new Hint());

        assertThat(result.getTags()).containsOnlyKeys(ErrorReporter.TRACE_ID_TAG, ErrorReporter.SOURCE_TAG);
        assertThat(Collections.list(result.getContexts().keys())).containsOnly("runtime");
        assertThat(result.getExtras()).isNullOrEmpty();
        assertThat(result.getMessage()).isNull();
        assertThat(result.getFingerprints()).isNull();
        assertThat(result.getLogger()).isNull();
    }

    @Test
    void 예외는_종류와_스택_위치만_남긴다() {
        SentryStackFrame frame = new SentryStackFrame();
        frame.setFunction("fail");
        frame.setLineno(42);
        frame.setVars(Map.of("accountNumber", SECRET));
        frame.setContextLine("String no = \"" + SECRET + "\";");
        frame.setPreContext(List.of(SECRET));
        frame.setPostContext(List.of(SECRET));
        Mechanism mechanism = new Mechanism();
        mechanism.setType("generic");
        mechanism.setDescription(SECRET);
        mechanism.setData(Map.of("account", SECRET));
        mechanism.setMeta(Map.of("account", SECRET));
        SentryException exception = new SentryException();
        exception.setType("IllegalStateException");
        exception.setValue(SECRET);
        exception.setMechanism(mechanism);
        exception.setStacktrace(new SentryStackTrace(List.of(frame)));
        SentryEvent event = reported();
        event.setExceptions(List.of(exception));

        SentryException result =
                scrubber.execute(event, new Hint()).getExceptions().getFirst();

        assertThat(result.getType()).isEqualTo("IllegalStateException");
        assertThat(result.getValue()).isNull();
        assertThat(result.getMechanism().getType()).isEqualTo("generic");
        assertThat(result.getMechanism().getDescription()).isNull();
        assertThat(result.getMechanism().getData()).isNull();
        assertThat(result.getMechanism().getMeta()).isNull();
        SentryStackFrame resultFrame = result.getStacktrace().getFrames().getFirst();
        assertThat(resultFrame.getFunction()).isEqualTo("fail");
        assertThat(resultFrame.getLineno()).isEqualTo(42);
        assertThat(resultFrame.getVars()).isNull();
        assertThat(resultFrame.getContextLine()).isNull();
        assertThat(resultFrame.getPreContext()).isNull();
        assertThat(resultFrame.getPostContext()).isNull();
    }

    @Test
    void HTTP_요청_문맥이_없으면_요청과_트랜잭션_이름을_지운다() {
        SentryEvent event = reported();
        Request request = new Request();
        request.setUrl("http://localhost/api/accounts/" + SECRET);
        event.setRequest(request);
        event.setTransaction("GET /api/accounts/" + SECRET);

        SentryEvent result = scrubber.execute(event, new Hint());

        assertThat(result.getRequest()).isNull();
        assertThat(result.getTransaction()).isNull();
    }

    @Test
    void 추적_문맥은_ID만_남긴다() {
        SpanContext span = new SpanContext("http.client");
        span.setDescription("GET https://bank.example/accounts/" + SECRET);
        span.setData("account", SECRET);
        span.setTag("account", SECRET);
        SentryEvent event = reported();
        event.getContexts().setTrace(span);

        SpanContext result = scrubber.execute(event, new Hint()).getContexts().getTrace();

        assertThat(result.getTraceId()).isEqualTo(span.getTraceId());
        assertThat(result.getSpanId()).isEqualTo(span.getSpanId());
        assertThat(result.getDescription()).isNull();
        // 새 SpanContext 는 스레드 id·이름을 스스로 넣는다(고객 입력 아님). SDK 가 다른 값을 넣기 시작하면 여기서 안다
        assertThat(result.getData()).containsOnlyKeys("thread.id", "thread.name");
        assertThat(result.getTags()).isEmpty();
        assertThat(result.getOperation()).doesNotContain(SECRET);
    }

    @Test
    void 첨부는_지운다() {
        Hint hint = new Hint();
        hint.addAttachment(new Attachment(SECRET.getBytes(), "memo.txt"));

        scrubber.execute(reported(), hint);

        assertThat(hint.getAttachments()).isEmpty();
    }

    @Test
    void 로그와_메트릭은_보내지_않는다() {
        assertThat(scrubber.execute(new SentryLogEvent(new SentryId(), 0d, SECRET, SentryLogLevel.INFO)))
                .isNull();
        assertThat(scrubber.execute(new SentryMetricsEvent(new SentryId(), 0d, SECRET, "counter", 1d), new Hint()))
                .isNull();
    }

    @Test
    void 정제하다_실패하면_원본을_보내지_않고_버린다() {
        SentryEvent event = reported();
        List<SentryException> broken = new ArrayList<>();
        broken.add(null);
        event.setExceptions(broken);

        assertThat(scrubber.execute(event, new Hint())).isNull();
    }

    private static SentryEvent reported() {
        SentryEvent event = new SentryEvent();
        event.setTag(ErrorReporter.TRACE_ID_TAG, "trace-1");
        event.setTag(ErrorReporter.SOURCE_TAG, "http_unexpected");
        return event;
    }
}
