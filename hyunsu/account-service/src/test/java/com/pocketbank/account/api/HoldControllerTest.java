package com.pocketbank.account.api;

import static com.pocketbank.TestCustomers.CUSTOMER;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.boot.test.context.SpringBootTest.WebEnvironment.RANDOM_PORT;

import com.jayway.jsonpath.JsonPath;
import com.pocketbank.TestAccounts;
import com.pocketbank.TestcontainersConfiguration;
import com.pocketbank.shared.CustomerIdHeader;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.client.RestTestClient;

// 대외계가 부르는 보류 내부 API. 같은 보류 번호로 다시 불러도 결과가 같고, 업무 거절은 우리 규격의 4xx 로 온다
@SpringBootTest(webEnvironment = RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
@AutoConfigureRestTestClient
class HoldControllerTest {

    @Autowired
    RestTestClient restTestClient;

    @Autowired
    JdbcClient jdbcClient;

    final List<String> createdAccountNumbers = new ArrayList<>();

    @BeforeEach
    void 고객_id_헤더() {
        restTestClient = restTestClient
                .mutate()
                .defaultHeader(CustomerIdHeader.NAME, CUSTOMER.toString())
                .build();
    }

    @AfterEach
    void 커밋된_계좌_지우기() {
        TestAccounts.deleteAll(createdAccountNumbers);
    }

    @Test
    void 묶고_같은_번호로_다시_묶어도_한_번만_묶이고_확정하면_잔액이_준다() {
        String account = openWith(1000);
        UUID holdId = UUID.randomUUID();

        String first = place(holdId, account, 700, 200, "SUCCESS");
        place(holdId, account, 700, 200, "SUCCESS");
        String settled = post("/internal/holds/" + holdId + "/settle", 200, "SUCCESS");

        assertThat(JsonPath.<String>read(first, "$.data.status")).isEqualTo("HELD");
        assertThat(JsonPath.<Integer>read(first, "$.data.amount")).isEqualTo(700);
        assertThat(JsonPath.<String>read(settled, "$.data.status")).isEqualTo("SETTLED");
        assertThat(balanceOf(account)).isEqualTo(300);
    }

    @Test
    void 지급_가능_잔액이_모자라면_422_INSUFFICIENT_BALANCE() {
        String account = openWith(500);

        place(UUID.randomUUID(), account, 700, 422, "INSUFFICIENT_BALANCE");
    }

    @Test
    void 무효로_남긴_번호로_묶으면_409_HOLD_VOIDED() {
        String account = openWith(1000);
        UUID holdId = UUID.randomUUID();

        String voided = post("/internal/holds/" + holdId + "/void", 200, "SUCCESS");
        place(holdId, account, 700, 409, "HOLD_VOIDED");

        assertThat(JsonPath.<String>read(voided, "$.data.status")).isEqualTo("VOIDED");
        assertThat(JsonPath.<Object>read(voided, "$.data.amount")).isNull();
    }

    @Test
    void 오래_묶인_보류_번호를_돌려준다() {
        String account = openWith(1000);
        UUID holdId = UUID.randomUUID();
        place(holdId, account, 100, 200, "SUCCESS");

        String body = restTestClient
                .get()
                .uri("/internal/holds?heldBefore={at}", Instant.now().plusSeconds(60))
                .exchange()
                .expectStatus()
                .isOk()
                .returnResult(String.class)
                .getResponseBody();

        assertThat(JsonPath.<List<String>>read(body, "$.data.holdIds")).contains(holdId.toString());
    }

    private String place(UUID holdId, String account, int amount, int status, String code) {
        return expect(
                restTestClient
                        .put()
                        .uri("/internal/holds/" + holdId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(Map.of("accountNumber", account, "amount", amount)),
                status,
                code);
    }

    private String post(String uri, int status, String code) {
        return expect(restTestClient.post().uri(uri), status, code);
    }

    private static String expect(RestTestClient.RequestHeadersSpec<?> request, int status, String code) {
        String body = request.exchange()
                .expectStatus()
                .isEqualTo(status)
                .returnResult(String.class)
                .getResponseBody();
        assertThat(JsonPath.<String>read(body, "$.code")).isEqualTo(code);
        return body;
    }

    private String openWith(int amount) {
        String body = expect(
                restTestClient
                        .post()
                        .uri("/internal/accounts")
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(Map.of("ownerName", "홍길동")),
                201,
                "SUCCESS");
        String account = JsonPath.read(body, "$.data.accountNumber");
        createdAccountNumbers.add(account);
        expect(
                restTestClient
                        .post()
                        .uri("/internal/accounts/" + account + "/deposits")
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(Map.of("amount", amount)),
                200,
                "SUCCESS");
        return account;
    }

    private int balanceOf(String account) {
        return Integer.parseInt(TestAccounts.balanceOf(jdbcClient, account));
    }
}
