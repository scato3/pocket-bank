package com.pocketbank.external;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.tomakehurst.wiremock.http.Fault;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

// 상대 은행 HTTP 응답을 TransferOutcome 으로 옮기는지 본다. 응답을 못 받은 경우는 실패가 아니라 결과 모름이어야 한다
class ExternalBankApiTest {

    @RegisterExtension
    static WireMockExtension bank = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    private static final Duration READ_TIMEOUT = Duration.ofMillis(500);

    private static final Instant REQUESTED_AT = Instant.parse("2026-12-08T01:00:00Z");

    private final UUID requestId = UUID.randomUUID();

    @Test
    void 상대_은행이_완료하면_COMPLETED이고_요청_번호를_함께_보낸다() {
        bank.stubFor(post("/transfers").willReturn(okJson("{\"status\":\"COMPLETED\"}")));

        assertThat(send(bank.baseUrl())).isEqualTo(TransferOutcome.COMPLETED);
        bank.verify(postRequestedFor(urlEqualTo("/transfers"))
                .withRequestBody(equalToJson("{\"requestId\":\"" + requestId
                        + "\",\"bankCode\":\"088\",\"accountNumber\":\"100-0000000001\",\"amount\":700,"
                        + "\"requestedAt\":\"2026-12-08T01:00:00Z\"}")));
    }

    @Test
    void 상대_은행이_거절하면_REJECTED() {
        bank.stubFor(post("/transfers").willReturn(okJson("{\"status\":\"REJECTED\",\"reason\":\"NO_ACCOUNT\"}")));

        assertThat(send(bank.baseUrl())).isEqualTo(TransferOutcome.REJECTED);
    }

    @Test
    void 응답이_읽기_시간_상한보다_늦으면_실패가_아니라_UNKNOWN() {
        bank.stubFor(post("/transfers")
                .willReturn(okJson("{\"status\":\"COMPLETED\"}").withFixedDelay((int) READ_TIMEOUT.toMillis() * 3)));

        assertThat(send(bank.baseUrl())).isEqualTo(TransferOutcome.UNKNOWN);
    }

    @Test
    void 상대_은행_5xx는_처리했는지_몰라_UNKNOWN() {
        bank.stubFor(post("/transfers").willReturn(aResponse().withStatus(503)));

        assertThat(send(bank.baseUrl())).isEqualTo(TransferOutcome.UNKNOWN);
    }

    @Test
    void 요청을_보낸_뒤_연결이_끊기면_UNKNOWN() {
        bank.stubFor(post("/transfers").willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)));

        assertThat(send(bank.baseUrl())).isEqualTo(TransferOutcome.UNKNOWN);
    }

    @Test
    void 모르는_상태값은_UNKNOWN() {
        bank.stubFor(post("/transfers").willReturn(okJson("{\"status\":\"PROCESSING\"}")));

        assertThat(send(bank.baseUrl())).isEqualTo(TransferOutcome.UNKNOWN);
    }

    @Test
    void 연결조차_안_되면_요청이_닿지_않아_NOT_DELIVERED() throws IOException {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }

        assertThat(send("http://localhost:" + closedPort)).isEqualTo(TransferOutcome.NOT_DELIVERED);
    }

    @Test
    void 조회해서_완료면_COMPLETED_거절이면_REJECTED() {
        bank.stubFor(get("/transfers/" + requestId).willReturn(okJson("{\"status\":\"COMPLETED\"}")));
        assertThat(api(bank.baseUrl()).inquire(requestId)).isEqualTo(InquiryOutcome.COMPLETED);

        bank.stubFor(get("/transfers/" + requestId).willReturn(okJson("{\"status\":\"REJECTED\"}")));
        assertThat(api(bank.baseUrl()).inquire(requestId)).isEqualTo(InquiryOutcome.REJECTED);
    }

    @Test
    void 상대_은행_규격의_404면_NOT_FOUND() {
        bank.stubFor(get("/transfers/" + requestId)
                .willReturn(aResponse()
                        .withStatus(404)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"status\":\"NOT_FOUND\"}")));

        assertThat(api(bank.baseUrl()).inquire(requestId)).isEqualTo(InquiryOutcome.NOT_FOUND);
    }

    @Test
    void 규격_본문이_없는_404는_경로_설정_오류일_수_있어_UNKNOWN() {
        bank.stubFor(get("/transfers/" + requestId).willReturn(aResponse().withStatus(404)));

        assertThat(api(bank.baseUrl()).inquire(requestId)).isEqualTo(InquiryOutcome.UNKNOWN);
    }

    @Test
    void 조회가_늦거나_5xx면_UNKNOWN() {
        bank.stubFor(get("/transfers/" + requestId)
                .willReturn(okJson("{\"status\":\"COMPLETED\"}").withFixedDelay((int) READ_TIMEOUT.toMillis() * 3)));
        assertThat(api(bank.baseUrl()).inquire(requestId)).isEqualTo(InquiryOutcome.UNKNOWN);

        bank.stubFor(get("/transfers/" + requestId).willReturn(aResponse().withStatus(503)));
        assertThat(api(bank.baseUrl()).inquire(requestId)).isEqualTo(InquiryOutcome.UNKNOWN);
    }

    @Test
    void 조회는_연결이_안_돼도_실패의_근거가_아니라_UNKNOWN() throws IOException {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }

        assertThat(api("http://localhost:" + closedPort).inquire(requestId)).isEqualTo(InquiryOutcome.UNKNOWN);
    }

    @Test
    void 정산_파일을_그대로_내려받고_아직_없으면_예외() {
        bank.stubFor(get("/settlements/2026-12-07").willReturn(aResponse().withBody("H,2026-12-07\nT,0,0\n")));
        bank.stubFor(get("/settlements/2026-12-08").willReturn(aResponse().withStatus(404)));
        ByteArrayOutputStream target = new ByteArrayOutputStream();

        api(bank.baseUrl()).downloadSettlementFile(LocalDate.parse("2026-12-07"), 1_000, target);
        assertThat(target.toString(StandardCharsets.UTF_8)).isEqualTo("H,2026-12-07\nT,0,0\n");

        assertThatThrownBy(() -> api(bank.baseUrl())
                        .downloadSettlementFile(LocalDate.parse("2026-12-08"), 1_000, new ByteArrayOutputStream()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("status=404");
    }

    @Test
    void 정산_파일이_상한을_넘으면_받다가_멈춘다() {
        String body = "H,2026-12-07\nT,0,0\n";
        bank.stubFor(get("/settlements/2026-12-07").willReturn(aResponse().withBody(body)));
        int size = body.getBytes(StandardCharsets.UTF_8).length;

        api(bank.baseUrl()).downloadSettlementFile(LocalDate.parse("2026-12-07"), size, new ByteArrayOutputStream());
        assertThatThrownBy(() -> api(bank.baseUrl())
                        .downloadSettlementFile(LocalDate.parse("2026-12-07"), size - 1, new ByteArrayOutputStream()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("larger than " + (size - 1));
    }

    @Test
    void 상대_은행이_기록을_잃었다고_답하면_따로_알아볼_수_있는_예외() {
        ByteArrayOutputStream target = new ByteArrayOutputStream();
        bank.stubFor(get("/settlements/2026-12-07")
                .willReturn(aResponse().withStatus(410).withBody("RECORDS_LOST")));
        bank.stubFor(get("/settlements/2026-12-08").willReturn(aResponse().withStatus(410)));

        assertThatThrownBy(
                        () -> api(bank.baseUrl()).downloadSettlementFile(LocalDate.parse("2026-12-07"), 1_000, target))
                .isInstanceOf(SettlementRecordsLostException.class);
        assertThatThrownBy(
                        () -> api(bank.baseUrl()).downloadSettlementFile(LocalDate.parse("2026-12-08"), 1_000, target))
                .isInstanceOf(IllegalStateException.class)
                .isNotInstanceOf(SettlementRecordsLostException.class);
    }

    private ExternalBankApi api(String baseUrl) {
        return new ExternalBankApi(new ExternalBankProperties(baseUrl, Duration.ofMillis(500), READ_TIMEOUT));
    }

    private TransferOutcome send(String baseUrl) {
        return api(baseUrl)
                .send(new OutboundTransfer(requestId, "088", "100-0000000001", new BigDecimal("700"), REQUESTED_AT));
    }
}
