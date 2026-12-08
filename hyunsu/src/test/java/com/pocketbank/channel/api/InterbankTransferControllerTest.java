package com.pocketbank.channel.api;

import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static com.pocketbank.TestAccounts.balanceOf;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.boot.test.context.SpringBootTest.WebEnvironment.RANDOM_PORT;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.jayway.jsonpath.JsonPath;
import com.pocketbank.TestAccounts;
import com.pocketbank.TestcontainersConfiguration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.client.RestTestClient;

// HTTP 요청부터 상대 은행(WireMock)까지. 응답 코드가 송금 상태를 따르는지 본다
@SpringBootTest(webEnvironment = RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
@AutoConfigureRestTestClient
class InterbankTransferControllerTest {

    private static final String IDEMPOTENCY_KEY = "Idempotency-Key";

    @RegisterExtension
    static WireMockExtension bank = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    @DynamicPropertySource
    static void externalBank(DynamicPropertyRegistry registry) {
        registry.add("pocketbank.external-bank.base-url", bank::baseUrl);
        registry.add("pocketbank.external-bank.read-timeout", () -> "300ms");
    }

    @Autowired
    RestTestClient restTestClient;

    @Autowired
    JdbcClient jdbcClient;

    final List<String> createdAccountNumbers = new ArrayList<>();

    @AfterEach
    void 커밋된_계좌_지우기() {
        TestAccounts.deleteAll(createdAccountNumbers);
    }

    @Test
    void 상대_은행이_완료하면_200이고_잔액이_줄고_거래_내역에_타행_송금이_남는다() {
        bank.stubFor(post("/transfers").willReturn(okJson("{\"status\":\"COMPLETED\"}")));
        String account = openWith("1000");

        String body = transfer(account, 200);

        assertThat(JsonPath.<String>read(body, "$.data.status")).isEqualTo("SUCCEEDED");
        assertThat(balanceOf(jdbcClient, account)).isEqualTo("300");
        String history = restTestClient
                .get()
                .uri("/api/accounts/{no}/transactions", account)
                .exchange()
                .expectStatus()
                .isOk()
                .returnResult(String.class)
                .getResponseBody();
        assertThat(JsonPath.<List<String>>read(history, "$.data.items[*].type"))
                .containsExactly("INTERBANK_TRANSFER_OUT", "DEPOSIT");
    }

    @Test
    void 상대_은행이_늦으면_202이고_돈은_보류된_채_조회로_상태를_본다() {
        bank.stubFor(post("/transfers")
                .willReturn(okJson("{\"status\":\"COMPLETED\"}").withFixedDelay(1500)));
        String account = openWith("1000");

        String body = transfer(account, 202);

        assertThat(JsonPath.<String>read(body, "$.data.status")).isEqualTo("UNKNOWN");
        assertThat(jdbcClient
                        .sql("SELECT held_amount::text FROM accounts WHERE account_number = :no")
                        .param("no", account)
                        .query(String.class)
                        .single())
                .isEqualTo("700");
        assertThat(balanceOf(jdbcClient, account)).isEqualTo("1000");
        String transactionId = JsonPath.read(body, "$.data.transactionId");
        String status = restTestClient
                .get()
                .uri("/api/accounts/{no}/interbank-transfers/{id}", account, UUID.fromString(transactionId))
                .exchange()
                .expectStatus()
                .isOk()
                .returnResult(String.class)
                .getResponseBody();
        assertThat(JsonPath.<String>read(status, "$.data.status")).isEqualTo("UNKNOWN");
    }

    @Test
    void 상대_은행이_거절하면_422이고_보류가_풀린다() {
        bank.stubFor(post("/transfers").willReturn(okJson("{\"status\":\"REJECTED\"}")));
        String account = openWith("1000");

        String body = transfer(account, 422);

        assertThat(JsonPath.<String>read(body, "$.code")).isEqualTo("INTERBANK_TRANSFER_REJECTED");
        assertThat(jdbcClient
                        .sql("SELECT held_amount::text FROM accounts WHERE account_number = :no")
                        .param("no", account)
                        .query(String.class)
                        .single())
                .isEqualTo("0");
    }

    @Test
    void 은행_코드가_숫자_세_자리가_아니면_400() {
        String account = openWith("1000");

        restTestClient
                .post()
                .uri("/api/accounts/{no}/interbank-transfers", account)
                .header(IDEMPOTENCY_KEY, UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("toBankCode", "88", "toAccountNumber", "100-0000000001", "amount", 700))
                .exchange()
                .expectStatus()
                .isBadRequest();
    }

    private String transfer(String account, int expectedStatus) {
        return restTestClient
                .post()
                .uri("/api/accounts/{no}/interbank-transfers", account)
                .header(IDEMPOTENCY_KEY, UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("toBankCode", "088", "toAccountNumber", "100-0000000001", "amount", 700))
                .exchange()
                .expectStatus()
                .isEqualTo(expectedStatus)
                .returnResult(String.class)
                .getResponseBody();
    }

    private String openWith(String amount) {
        String body = restTestClient
                .post()
                .uri("/api/accounts")
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("ownerName", "홍길동"))
                .exchange()
                .expectStatus()
                .isCreated()
                .returnResult(String.class)
                .getResponseBody();
        String account = JsonPath.read(body, "$.data.accountNumber");
        createdAccountNumbers.add(account);
        restTestClient
                .post()
                .uri("/api/accounts/{no}/deposits", account)
                .header(IDEMPOTENCY_KEY, UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("amount", Integer.parseInt(amount)))
                .exchange()
                .expectStatus()
                .isOk();
        return account;
    }
}
