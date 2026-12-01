package com.pocketbank.shared;

import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.JsonPath;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import org.apache.catalina.connector.CoyoteAdapter;
import org.apache.catalina.connector.Request;
import org.apache.catalina.connector.Response;
import org.apache.coyote.CoyoteTestSupport;
import org.apache.coyote.OutputBuffer;
import org.junit.jupiter.api.Test;

// Tomcat 오류 밸브가 언제 본문을 쓰고 언제 손대지 않는지 직접 본다. 실제 Tomcat 경로(경로의 NUL)는 AccountControllerTest
// 본문이 이미 쓰인 응답·이미 보고된 오류는 실제 요청으로 만들기 어려워 Tomcat 응답 객체를 직접 만든다
// 부모 invoke 는 report 를 부르기 전에 응답의 일시 정지를 푼다(setSuspended(false)). 여기서도 같이 한다
class JsonErrorReportValveTest {

    private final JsonErrorReportValve valve = new JsonErrorReportValve();
    private final CapturingOutput output = new CapturingOutput();

    @Test
    void sendError로_표시된_오류_응답이면_ApiResponse_JSON을_쓴다() throws IOException {
        // 아래 "건드리지 않는다" 테스트들이 헛돌지 않는다는 대조군이다
        Response response = response();
        response.sendError(400);
        response.setSuspended(false);

        valve.report(null, response, null);

        assertThat(response.getContentType()).startsWith("application/json");
        assertThat(JsonPath.<String>read(output.body(), "$.code")).isEqualTo("INVALID_REQUEST");
    }

    @Test
    void 정상_응답은_건드리지_않는다() {
        Response response = response();
        response.setStatus(200);

        valve.report(null, response, null);

        assertUntouched(response);
    }

    @Test
    void 본문이_이미_쓰인_오류_응답은_건드리지_않는다() throws IOException {
        Response response = response();
        response.sendError(400);
        response.setSuspended(false);
        response.getOutputStream().write("already".getBytes(StandardCharsets.UTF_8));

        valve.report(null, response, null);

        assertThat(response.getContentType()).isNull();
        assertThat(response.getContentWritten()).isEqualTo("already".length());
    }

    @Test
    void sendError_없이_상태만_정한_응답은_건드리지_않는다() {
        // 예: 인증 진입점이 setStatus(401)만 하는 경우. 오류 코드를 덮어쓰면 클라이언트가 원인을 잘못 읽는다
        Response response = response();
        response.setStatus(401);

        valve.report(null, response, null);

        assertUntouched(response);
    }

    @Test
    void 이미_보고된_오류는_다시_쓰지_않는다() throws IOException {
        Response response = response();
        response.sendError(400);
        response.setSuspended(false);
        response.getCoyoteResponse().setErrorReported();

        valve.report(null, response, null);

        assertUntouched(response);
    }

    private Response response() {
        org.apache.coyote.Response coyote = new org.apache.coyote.Response();
        org.apache.coyote.Request coyoteRequest = new org.apache.coyote.Request();
        coyoteRequest.setResponse(coyote);
        coyote.setRequest(coyoteRequest);
        // 응답을 끝낼 때(finishResponse) Tomcat 이 요청의 입력도 닫으려고 노트에 붙은 요청 객체를 찾는다
        coyoteRequest.setNote(CoyoteAdapter.ADAPTER_NOTES, new Request(null, coyoteRequest));
        coyote.setOutputBuffer(output);
        CoyoteTestSupport.allowIo(coyote);
        return new Response(coyote);
    }

    private void assertUntouched(Response response) {
        assertThat(response.getContentType()).isNull();
        assertThat(response.getContentWritten()).isZero();
        assertThat(output.body()).isEmpty();
    }

    private static final class CapturingOutput implements OutputBuffer {

        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();

        @Override
        public int doWrite(ByteBuffer chunk) {
            int length = chunk.remaining();
            byte[] copy = new byte[length];
            chunk.get(copy);
            bytes.write(copy, 0, length);
            return length;
        }

        @Override
        public long getBytesWritten() {
            return bytes.size();
        }

        String body() {
            return bytes.toString(StandardCharsets.UTF_8);
        }
    }
}
