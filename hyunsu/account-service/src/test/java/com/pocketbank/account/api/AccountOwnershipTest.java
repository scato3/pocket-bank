package com.pocketbank.account.api;

import static com.pocketbank.TestAccounts.balanceOf;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.boot.test.context.SpringBootTest.WebEnvironment.RANDOM_PORT;

import com.jayway.jsonpath.JsonPath;
import com.pocketbank.TestAccounts;
import com.pocketbank.TestcontainersConfiguration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.client.RestTestClient;

// 내부 API 가 고객 id 헤더(채널계가 토큰에서 꺼낸 값)로 계좌 주인을 확인하는지 본다
@SpringBootTest(webEnvironment = RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
@AutoConfigureRestTestClient
class AccountOwnershipTest {

    private static final String CUSTOMER = "X-Customer-Id";
    private static final UUID OWNER = UUID.randomUUID();
    private static final UUID STRANGER = UUID.randomUUID();

    @Autowired
    RestTestClient restTestClient;

    @Autowired
    JdbcClient jdbcClient;

    final List<String> created = new ArrayList<>();

    @AfterEach
    void 커밋된_계좌_지우기() {
        TestAccounts.deleteAll(created);
    }

    @ParameterizedTest
    @ValueSource(strings = {"deposits", "withdrawals"})
    void 남의_계좌에_입출금하면_404이고_잔액은_그대로다(String path) {
        String account = openWith(OWNER, 10_000);

        expect(post(STRANGER, "/internal/accounts/" + account + "/" + path, Map.of("amount", 1000)), 404);
        assertThat(balanceOf(jdbcClient, account)).isEqualTo("10000");
    }

    @Test
    void 남의_계좌에서_이체하면_404이고_내_계좌로는_보낼_수_있다() {
        String owners = openWith(OWNER, 10_000);
        String strangers = openWith(STRANGER, 10_000);

        expect(
                post(
                        STRANGER,
                        "/internal/accounts/" + owners + "/transfers",
                        Map.of("toAccountNumber", strangers, "amount", 1000)),
                404);
        expect(
                post(
                        STRANGER,
                        "/internal/accounts/" + strangers + "/transfers",
                        Map.of("toAccountNumber", owners, "amount", 1000)),
                200);

        assertThat(balanceOf(jdbcClient, owners)).isEqualTo("11000");
        assertThat(balanceOf(jdbcClient, strangers)).isEqualTo("9000");
    }

    @ParameterizedTest
    @ValueSource(strings = {"suspend", "close"})
    void 남의_계좌_상태를_바꾸면_404다(String path) {
        String account = openWith(OWNER, 0);

        expect(
                restTestClient
                        .post()
                        .uri("/internal/accounts/" + account + "/" + path)
                        .header(CUSTOMER, STRANGER.toString()),
                404);
    }

    @Test
    void 남의_거래를_취소하면_404이고_돈은_그대로다() {
        String account = openWith(OWNER, 10_000);
        String transactionId = JsonPath.read(
                expect(post(OWNER, "/internal/accounts/" + account + "/withdrawals", Map.of("amount", 1000)), 200),
                "$.data.transactionId");

        expect(
                post(STRANGER, "/internal/accounts/" + account + "/transactions/" + transactionId + "/cancel", null),
                404);
        assertThat(balanceOf(jdbcClient, account)).isEqualTo("9000");
    }

    @Test
    void 내_계좌번호로_남의_거래를_취소하면_거래_없음이고_돈은_그대로다() {
        String owners = openWith(OWNER, 10_000);
        String strangers = openWith(STRANGER, 10_000);
        String transactionId = JsonPath.read(
                expect(post(OWNER, "/internal/accounts/" + owners + "/withdrawals", Map.of("amount", 1000)), 200),
                "$.data.transactionId");

        String body = expect(
                post(STRANGER, "/internal/accounts/" + strangers + "/transactions/" + transactionId + "/cancel", null),
                404);

        assertThat(JsonPath.<String>read(body, "$.code")).isEqualTo("TRANSACTION_NOT_FOUND");
        assertThat(balanceOf(jdbcClient, owners)).isEqualTo("9000");
    }

    @Test
    void 남의_거래내역은_404다() {
        String account = openWith(OWNER, 1000);

        expect(
                restTestClient
                        .get()
                        .uri("/internal/accounts/" + account + "/transactions")
                        .header(CUSTOMER, STRANGER.toString()),
                404);
    }

    @Test
    void 남의_계좌에_보류를_걸면_404다() {
        String account = openWith(OWNER, 10_000);

        expect(
                restTestClient
                        .put()
                        .uri("/internal/holds/" + UUID.randomUUID())
                        .header(CUSTOMER, STRANGER.toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(Map.of("accountNumber", account, "amount", 1000)),
                404);
        assertThat(jdbcClient
                        .sql("SELECT held_amount::text FROM accounts WHERE account_number = :no")
                        .param("no", account)
                        .query(String.class)
                        .single())
                .isEqualTo("0");
    }

    @Test
    void 내_계좌_목록에는_내_계좌만_개설순으로_나온다() {
        String first = openWith(OWNER, 0);
        String second = openWith(OWNER, 0);
        openWith(STRANGER, 0);

        String body = expect(restTestClient.get().uri("/internal/accounts").header(CUSTOMER, OWNER.toString()), 200);

        assertThat(JsonPath.<List<String>>read(body, "$.data.accounts[*].accountNumber"))
                .containsExactly(first, second);
    }

    @Test
    void 같은_개설_멱등키를_남이_쓰면_첫_계좌를_돌려주지_않는다() {
        String key = UUID.randomUUID().toString();
        created.add(JsonPath.read(expect(open(OWNER, key), 201), "$.data.accountNumber"));

        String body = expect(open(STRANGER, key), 422);

        assertThat(JsonPath.<String>read(body, "$.code")).isEqualTo("IDEMPOTENCY_KEY_REUSED");
    }

    @Test
    void 고객_id_헤더가_없으면_400이다() {
        expect(
                restTestClient
                        .post()
                        .uri("/internal/accounts")
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(Map.of("ownerName", "홍길동")),
                400);
    }

    @Test
    void 주인_열이_생기기_전_계좌는_아무도_쓰지_못하지만_이체는_받는다() {
        String legacy = "100-" + (9_000_000_000L + System.nanoTime() % 900_000_000L);
        JdbcClient.create(TestcontainersConfiguration.ownerDataSource())
                .sql(
                        "INSERT INTO accounts (account_number, owner_name, status, opened_at) VALUES (:no, '예전', 'ACTIVE', now())")
                .param("no", legacy)
                .update();
        created.add(legacy);
        String mine = openWith(OWNER, 10_000);

        expect(post(OWNER, "/internal/accounts/" + legacy + "/deposits", Map.of("amount", 1000)), 404);
        expect(
                post(
                        OWNER,
                        "/internal/accounts/" + mine + "/transfers",
                        Map.of("toAccountNumber", legacy, "amount", 1000)),
                200);

        assertThat(balanceOf(jdbcClient, legacy)).isEqualTo("1000");
    }

    private String openWith(UUID customer, long amount) {
        String account =
                JsonPath.read(expect(open(customer, UUID.randomUUID().toString()), 201), "$.data.accountNumber");
        created.add(account);
        if (amount > 0) {
            expect(post(customer, "/internal/accounts/" + account + "/deposits", Map.of("amount", amount)), 200);
        }
        return account;
    }

    private RestTestClient.RequestHeadersSpec<?> open(UUID customer, String key) {
        return restTestClient
                .post()
                .uri("/internal/accounts")
                .header(CUSTOMER, customer.toString())
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("ownerName", "홍길동"));
    }

    private RestTestClient.RequestHeadersSpec<?> post(UUID customer, String uri, Object body) {
        RestTestClient.RequestBodySpec request = restTestClient
                .post()
                .uri(uri)
                .header(CUSTOMER, customer.toString())
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON);
        if (body != null) {
            request.body(body);
        }
        return request;
    }

    private static String expect(RestTestClient.RequestHeadersSpec<?> request, int status) {
        return request.exchange()
                .expectStatus()
                .isEqualTo(status)
                .expectBody(String.class)
                .returnResult()
                .getResponseBody();
    }
}
