package com.pocketbank.shared;

import java.io.IOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.catalina.connector.Request;
import org.apache.catalina.connector.Response;
import org.apache.catalina.valves.ErrorReportValve;
import org.apache.coyote.ActionCode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import tools.jackson.databind.json.JsonMapper;

// 스프링까지 오지 않고 Tomcat 이 먼저 거절한 요청(경로의 NUL·깨진 UTF-8 등)의 오류 본문을 ApiResponse JSON 으로 쓴다(레슨 10)
// 기본 ErrorReportValve 는 서버 이름·버전이 든 HTML 을 쓴다. 클라이언트는 오류 형식이 하나여야 code 로 분기할 수 있다
// 스프링 빈이 아니다(Tomcat 이 만든다, TomcatErrorPageConfig). 그래서 주입 대신 자기 JsonMapper 를 둔다
// 함정: 웹 응답 JsonMapper 의 출력 설정(예: null 필드 빼기)을 바꾸면 이 본문과 형식이 어긋난다. 그때 여기도 맞춘다
public class JsonErrorReportValve extends ErrorReportValve {

    private static final Logger log = LoggerFactory.getLogger(JsonErrorReportValve.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    // 부모(ErrorReportValve.report)와 같은 조건으로 건너뛴다: 오류 상태가 아님, 본문이 이미 쓰임(스프링이 ApiResponse 를 쓴 경우),
    // 보고할 오류가 아님(sendError 없이 상태만 정한 응답) 또는 이미 보고함(setErrorReported 가 둘 다 false), 연결이 끊겨 쓸 수 없음
    @Override
    protected void report(Request request, Response response, Throwable throwable) {
        int status = response.getStatus();
        if (status < 400 || response.getContentWritten() > 0 || !response.setErrorReported()) {
            return;
        }
        AtomicBoolean ioAllowed = new AtomicBoolean(false);
        response.getCoyoteResponse().action(ActionCode.IS_IO_ALLOWED, ioAllowed);
        if (!ioAllowed.get()) {
            return;
        }
        ErrorCode code = HttpErrorCodeMapper.toErrorCode(HttpStatusCode.valueOf(status));
        try {
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            response.setCharacterEncoding(StandardCharsets.UTF_8.name());
            Writer writer = response.getReporter();
            if (writer != null) {
                writer.write(JSON.writeValueAsString(ApiResponse.failure(code)));
                response.finishResponse();
            }
        } catch (IOException | IllegalStateException e) {
            // 오류 응답 쓰기마저 실패했다. 다시 던져도 부모 invoke 가 삼켜 원인을 남기는 게 전부다
            log.warn("failed to write JSON error response, status={}", status, e);
        }
    }
}
