package com.pocketbank.transfer;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.put;
import static com.github.tomakehurst.wiremock.client.WireMock.putRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static com.pocketbank.shared.BusinessErrorAssertions.assertRejected;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.pocketbank.shared.ErrorCode;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.web.client.RestClientException;

// 계정계 보류 API 응답을 셋으로 옮기는지 본다: 반영됨 / 업무 거절(BusinessException) / 모름(RestClientException)
class AccountHoldsClientTest {

    private static final UUID CUSTOMER = UUID.fromString("00000000-0000-0000-0000-00000000c0de");

    @RegisterExtension
    static WireMockExtension account = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    private final UUID holdId = UUID.randomUUID();

    @Test
    void 묶이면_계정계가_정한_금액과_상태를_돌려준다() {
        account.stubFor(put("/internal/holds/" + holdId)
                .willReturn(okJson("{\"code\":\"SUCCESS\",\"message\":\"success\",\"data\":{\"holdId\":\"" + holdId
                        + "\",\"status\":\"HELD\",\"amount\":700}}")));

        AccountHolds.Hold hold = client().place(holdId, CUSTOMER, "100-0000000001", new BigDecimal("700.0"));

        assertThat(hold.status()).isEqualTo(AccountHolds.Status.HELD);
        assertThat(hold.amount()).isEqualByComparingTo("700");
        account.verify(putRequestedFor(urlEqualTo("/internal/holds/" + holdId))
                .withHeader("X-Customer-Id", equalTo(CUSTOMER.toString()))
                .withRequestBody(equalToJson("{\"accountNumber\":\"100-0000000001\",\"amount\":700.0}")));
    }

    @Test
    void 업무_거절은_같은_코드의_업무_오류다() {
        account.stubFor(put("/internal/holds/" + holdId)
                .willReturn(aResponse()
                        .withStatus(409)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"code\":\"HOLD_VOIDED\",\"message\":\"취소된 보류 번호입니다\",\"data\":null}")));

        assertRejected(
                () -> client().place(holdId, CUSTOMER, "100-0000000001", new BigDecimal("700")), ErrorCode.HOLD_VOIDED);
    }

    @Test
    void 응답이_늦거나_5xx거나_본문이_비면_모름이다() {
        account.stubFor(post("/internal/holds/" + holdId + "/settle")
                .willReturn(okJson("{}").withFixedDelay(1500)));
        assertThatThrownBy(() -> client().settle(holdId)).isInstanceOf(RestClientException.class);

        account.stubFor(post("/internal/holds/" + holdId + "/settle")
                .willReturn(aResponse().withStatus(500)));
        assertThatThrownBy(() -> client().settle(holdId)).isInstanceOf(RestClientException.class);

        account.stubFor(post("/internal/holds/" + holdId + "/settle")
                .willReturn(okJson("{\"code\":\"SUCCESS\",\"message\":\"success\",\"data\":null}")));
        assertThatThrownBy(() -> client().settle(holdId)).isInstanceOf(RestClientException.class);
    }

    @Test
    void 무효_기록은_금액_없이_VOIDED다() {
        account.stubFor(post("/internal/holds/" + holdId + "/void")
                .willReturn(okJson("{\"code\":\"SUCCESS\",\"message\":\"success\",\"data\":{\"holdId\":\"" + holdId
                        + "\",\"status\":\"VOIDED\",\"amount\":null}}")));

        AccountHolds.Hold hold = client().voidHold(holdId);

        assertThat(hold.status()).isEqualTo(AccountHolds.Status.VOIDED);
        assertThat(hold.amount()).isNull();
    }

    @Test
    void 오래_묶인_보류_번호를_받는다() {
        account.stubFor(get(urlPathEqualTo("/internal/holds"))
                .willReturn(okJson(
                        "{\"code\":\"SUCCESS\",\"message\":\"success\",\"data\":{\"holdIds\":[\"" + holdId + "\"]}}")));

        assertThat(client().heldBefore(Instant.parse("2026-12-08T00:00:00Z"))).containsExactly(holdId);
    }

    private AccountHoldsClient client() {
        return new AccountHoldsClient(
                new AccountServiceProperties(account.baseUrl(), Duration.ofMillis(500), Duration.ofMillis(500)));
    }
}
