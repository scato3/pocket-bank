package com.pocketbank.channel.api;

import static com.pocketbank.TestAccounts.balanceOf;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.boot.test.context.SpringBootTest.WebEnvironment.RANDOM_PORT;

import com.jayway.jsonpath.JsonPath;
import com.pocketbank.TestAccounts;
import com.pocketbank.TestcontainersConfiguration;
import com.pocketbank.shared.RejectReason;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.client.EntityExchangeResult;
import org.springframework.test.web.servlet.client.RestTestClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

// HealthControllerTest 와 같은 설정이라 스프링 컨텍스트를 함께 쓴다
@SpringBootTest(webEnvironment = RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
@AutoConfigureRestTestClient
@ExtendWith(OutputCaptureExtension.class)
class AccountControllerTest {

    private static final String IDEMPOTENCY_KEY = "Idempotency-Key";

    @Autowired
    RestTestClient restTestClient;

    @Autowired
    JdbcClient jdbcClient;

    @Autowired
    PlatformTransactionManager transactionManager;

    // 실제 HTTP 요청이라 계좌가 커밋된다. 이 테스트가 만든 계좌만 원장과 함께 지운다
    // (전부 지우면 다른 테스트 클래스의 데이터도 건드리고, 원장이 남은 계좌에서 외래 키 위반이 난다)
    final List<String> createdAccountNumbers = new ArrayList<>();

    @AfterEach
    void 커밋된_계좌_지우기() {
        TestAccounts.deleteAll(createdAccountNumbers);
    }

    @Test
    void 계좌를_개설하면_201과_계좌_정보를_돌려준다() {
        restTestClient
                .post()
                .uri("/api/accounts")
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("ownerName", "홍길동"))
                .exchange()
                .expectStatus()
                .isCreated()
                .expectBody()
                .jsonPath("$.code")
                .isEqualTo("SUCCESS")
                .jsonPath("$.data.accountNumber")
                .value(String.class, no -> {
                    createdAccountNumbers.add(no);
                    assertThat(no).matches("100-\\d{10}");
                })
                .jsonPath("$.data.ownerName")
                .isEqualTo("홍길동")
                .jsonPath("$.data.balance")
                .isEqualTo(0)
                .jsonPath("$.data.status")
                .isEqualTo("ACTIVE")
                .jsonPath("$.data.openedAt")
                .value(String.class, at -> assertThat(at).endsWith("Z"))
                .jsonPath("$.data.id")
                .doesNotExist(); // 내부 id 가 응답에 나가지 않는다
    }

    @ParameterizedTest
    @MethodSource("blankOrTooLongNames")
    void 예금주_이름이_비었거나_너무_길면_400_INVALID_OWNER_NAME을_돌려준다(String ownerName) {
        // 엔티티가 숨은 문자 이름을 거부할 때와 같은 코드다(레슨 10 코드 통일). 없는 값만 형식 오류(INVALID_REQUEST)
        expectOpen(Map.of("ownerName", ownerName), 400, "INVALID_OWNER_NAME");
    }

    static Stream<String> blankOrTooLongNames() {
        return Stream.of("", "   ", "가".repeat(51));
    }

    @Test
    void 예금주_이름이_없으면_400_INVALID_REQUEST를_돌려준다() {
        expectOpen(Map.of(), 400, "INVALID_REQUEST");
    }

    @Test
    void 전각_공백만_있는_이름도_400을_돌려준다() {
        // 엔티티는 앞뒤 유니코드 공백(전각 공백 U+3000 포함)을 지운 뒤 빈 값으로 거부한다. 요청 검증이 이걸 놓치면 엔티티 예외가 500 으로 나간다
        // 확인: Hibernate Validator 9.1.5 의 @NotBlank 는 전각 공백만 있는 값도 거부한다(요청 검증 오류로 응답)
        expectOpen(Map.of("ownerName", "　　"), 400, "INVALID_OWNER_NAME");
    }

    @ParameterizedTest
    // 요청 검증(@NotBlank·@Size)은 통과하지만 엔티티 규칙에서 거부되는 값들. 처리하지 않으면 500 이 된다
    @ValueSource(strings = {"홍\u0000길동", "\u00A0\u00A0", "홍\n길동"})
    void 엔티티가_거부하는_숨은_문자_이름은_400_INVALID_OWNER_NAME을_돌려준다(String ownerName) {
        String body = expectOpen(Map.of("ownerName", ownerName), 400, "INVALID_OWNER_NAME");

        // 입력값이 응답에 섞이지 않고 고정 문구만 나간다
        assertThat(JsonPath.<String>read(body, "$.message")).isEqualTo("예금주 이름을 확인해 주세요");
    }

    @Test
    void 입금하면_200과_늘어난_잔액을_돌려준다() {
        String accountNumber = openAccount();

        restTestClient
                .post()
                .uri("/api/accounts/{accountNumber}/deposits", accountNumber)
                .header(IDEMPOTENCY_KEY, newKey())
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("amount", 1234))
                .exchange()
                .expectStatus()
                .isOk()
                .expectBody()
                .jsonPath("$.code")
                .isEqualTo("SUCCESS")
                .jsonPath("$.data.account.accountNumber")
                .isEqualTo(accountNumber)
                .jsonPath("$.data.account.balance")
                .isEqualTo(1234)
                .jsonPath("$.data.transactionId")
                .isEqualTo(latestTransactionId(accountNumber))
                .jsonPath("$.data.postedAt")
                .exists()
                .jsonPath("$.data")
                .value(Map.class, data -> assertThat(data).containsEntry("originalTransactionId", null));
        assertThat(balanceOf(jdbcClient, accountNumber)).isEqualTo("1234");
    }

    // 금액이 없으면 형식 오류(INVALID_REQUEST), 있지만 0 이하면 소수·최댓값 초과와 같은 INVALID_AMOUNT 다(레슨 10 코드 통일)
    // 0 이하는 요청 검증(@Positive)이, 소수·최댓값은 엔티티가 거부한다. 거부하는 곳이 달라도 코드는 같다
    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {
                "{}                    | INVALID_REQUEST",
                "{\"amount\": null}    | INVALID_REQUEST",
                "{\"amount\": 0}       | INVALID_AMOUNT",
                "{\"amount\": -1000}   | INVALID_AMOUNT"
            })
    void 금액이_없으면_INVALID_REQUEST_0_이하면_INVALID_AMOUNT(String body, String code) {
        String accountNumber = openAccount();

        expectDeposit(accountNumber, body, 400, code);
        assertThat(balanceOf(jdbcClient, accountNumber)).isEqualTo("0");
    }

    @ParameterizedTest
    // 요청 검증은 통과하지만 엔티티 금액 규칙에서 거부되는 값들. 처리하지 않으면 500 이 된다
    @ValueSource(strings = {"{\"amount\": 100.5}", "{\"amount\": 10000000000000000000}", "{\"amount\": 1E+2147483647}"})
    void 소수거나_최댓값을_넘는_금액이면_400_INVALID_AMOUNT를_돌려준다(String body) {
        String accountNumber = openAccount();

        expectDeposit(accountNumber, body, 400, "INVALID_AMOUNT");
        assertThat(balanceOf(jdbcClient, accountNumber)).isEqualTo("0");
    }

    @Test
    void 입금_후_잔액이_한도를_넘으면_422_BALANCE_LIMIT_EXCEEDED를_돌려준다() {
        String accountNumber = openAccount();
        deposit(accountNumber, "9999999999999999999");

        expectDeposit(accountNumber, "{\"amount\": 1}", 422, "BALANCE_LIMIT_EXCEEDED");
        assertThat(balanceOf(jdbcClient, accountNumber)).isEqualTo("9999999999999999999");
    }

    @Test
    void 없는_계좌에_입금하면_404_ACCOUNT_NOT_FOUND를_돌려준다() {
        String body = restTestClient
                .post()
                .uri("/api/accounts/{accountNumber}/deposits", "100-9999999999")
                .header(IDEMPOTENCY_KEY, newKey())
                .contentType(MediaType.APPLICATION_JSON)
                .body("{\"amount\": 1000}")
                .exchange()
                .expectStatus()
                .isNotFound()
                .expectBody(String.class)
                .returnResult()
                .getResponseBody();

        assertThat(JsonPath.<String>read(body, "$.code")).isEqualTo("ACCOUNT_NOT_FOUND");
        assertThat(JsonPath.<Object>read(body, "$.data")).isNull();
        // 전에는 오류 응답의 instance 에 요청 경로(계좌번호)가 실렸다(레슨 3 ④-b)
        assertThat(body).doesNotContain("100-9999999999");
    }

    @Test
    void 출금하면_200과_줄어든_잔액을_돌려준다() {
        String accountNumber = openAccount();
        deposit(accountNumber, "1000");

        restTestClient
                .post()
                .uri("/api/accounts/{accountNumber}/withdrawals", accountNumber)
                .header(IDEMPOTENCY_KEY, newKey())
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("amount", 300))
                .exchange()
                .expectStatus()
                .isOk()
                .expectBody()
                .jsonPath("$.code")
                .isEqualTo("SUCCESS")
                .jsonPath("$.data.account.accountNumber")
                .isEqualTo(accountNumber)
                .jsonPath("$.data.account.balance")
                .isEqualTo(700)
                .jsonPath("$.data.transactionId")
                .isEqualTo(latestTransactionId(accountNumber))
                .jsonPath("$.data.postedAt")
                .exists()
                .jsonPath("$.data")
                .value(Map.class, data -> assertThat(data).containsEntry("originalTransactionId", null));
        assertThat(balanceOf(jdbcClient, accountNumber)).isEqualTo("700");
    }

    @Test
    void 잔액보다_큰_출금은_422_INSUFFICIENT_BALANCE이고_잔액은_그대로다() {
        String accountNumber = openAccount();
        deposit(accountNumber, "1000");

        String body = expectWithdrawal(accountNumber, "{\"amount\": 1001}", 422, "INSUFFICIENT_BALANCE");

        assertThat(JsonPath.<String>read(body, "$.message")).isEqualTo("잔액이 부족합니다");
        assertThat(JsonPath.<Object>read(body, "$.data")).isNull();
        assertThat(balanceOf(jdbcClient, accountNumber)).isEqualTo("1000");
    }

    @ParameterizedTest
    // 빈 값은 형식 오류, 0·음수는 요청 검증이·소수와 최댓값은 엔티티가 거부하지만 모두 INVALID_AMOUNT 다
    @CsvSource(
            delimiter = '|',
            value = {
                "{}                                   | INVALID_REQUEST",
                "{\"amount\": 0}                      | INVALID_AMOUNT",
                "{\"amount\": null}                   | INVALID_REQUEST",
                "{\"amount\": -1000}                  | INVALID_AMOUNT",
                "{\"amount\": 100.5}                  | INVALID_AMOUNT",
                "{\"amount\": 10000000000000000000}   | INVALID_AMOUNT",
                "{\"amount\": 1E+2147483647}          | INVALID_AMOUNT"
            })
    void 잘못된_출금_금액은_400이고_잔액은_그대로다(String body, String code) {
        String accountNumber = openAccount();
        deposit(accountNumber, "1000");

        expectWithdrawal(accountNumber, body, 400, code);
        assertThat(balanceOf(jdbcClient, accountNumber)).isEqualTo("1000");
    }

    @Test
    void 없는_계좌에서_출금하면_404_ACCOUNT_NOT_FOUND를_돌려준다() {
        String body = expectWithdrawal("100-9999999999", "{\"amount\": 1000}", 404, "ACCOUNT_NOT_FOUND");

        assertThat(JsonPath.<Object>read(body, "$.data")).isNull();
        assertThat(body).doesNotContain("100-9999999999");
    }

    @Test
    void 이체하면_200과_보내는_계좌의_줄어든_잔액만_돌려준다() {
        String from = openAccount();
        String to = openAccount("김철수");
        deposit(from, "1000");

        String body = expectTransfer(from, Map.of("toAccountNumber", to, "amount", 300), 200, "SUCCESS");

        assertThat(JsonPath.<String>read(body, "$.data.account.accountNumber")).isEqualTo(from);
        assertThat(JsonPath.<Integer>read(body, "$.data.account.balance")).isEqualTo(700);
        assertThat(JsonPath.<String>read(body, "$.data.transactionId")).isEqualTo(latestTransactionId(from));
        assertThat(JsonPath.<String>read(body, "$.data.postedAt")).isNotNull();
        assertThat(JsonPath.<Object>read(body, "$.data.originalTransactionId")).isNull();
        assertThat(body).doesNotContain("김철수").doesNotContain(to);
        assertThat(balanceOf(jdbcClient, from)).isEqualTo("700");
        assertThat(balanceOf(jdbcClient, to)).isEqualTo("300");
    }

    @Test
    void 잔액보다_큰_이체는_422_INSUFFICIENT_BALANCE이고_두_계좌_모두_그대로다() {
        String from = openAccount();
        String to = openAccount("김철수");
        deposit(from, "1000");

        String body = expectTransfer(from, Map.of("toAccountNumber", to, "amount", 1001), 422, "INSUFFICIENT_BALANCE");

        assertThat(JsonPath.<Object>read(body, "$.data")).isNull();
        assertThat(balanceOf(jdbcClient, from)).isEqualTo("1000");
        assertThat(balanceOf(jdbcClient, to)).isEqualTo("0");
    }

    @Test
    void 같은_계좌로_이체하면_400_SAME_ACCOUNT_TRANSFER를_돌려준다() {
        String account = openAccount();
        deposit(account, "1000");

        String body = expectTransfer(
                account, Map.of("toAccountNumber", account, "amount", 300), 400, "SAME_ACCOUNT_TRANSFER");

        assertThat(JsonPath.<Object>read(body, "$.data")).isNull();
        assertThat(balanceOf(jdbcClient, account)).isEqualTo("1000");
    }

    @Test
    void 받는_계좌가_없으면_404_ACCOUNT_NOT_FOUND이고_보내는_계좌는_그대로다() {
        String from = openAccount();
        deposit(from, "1000");

        String body = expectTransfer(
                from, Map.of("toAccountNumber", "100-9999999999", "amount", 300), 404, "ACCOUNT_NOT_FOUND");

        assertThat(JsonPath.<Object>read(body, "$.data")).isNull();
        assertThat(body).doesNotContain("100-9999999999").doesNotContain(from);
        assertThat(balanceOf(jdbcClient, from)).isEqualTo("1000");
    }

    @Test
    void 보내는_계좌가_없으면_404_ACCOUNT_NOT_FOUND이고_받는_계좌는_그대로다() {
        String to = openAccount("김철수");

        // 100-0000000000 은 발급되지 않는 번호라 계좌번호 순서상 먼저 잠그는 쪽이 없는 경우다
        String body = expectTransfer(
                "100-0000000000", Map.of("toAccountNumber", to, "amount", 300), 404, "ACCOUNT_NOT_FOUND");

        assertThat(JsonPath.<Object>read(body, "$.data")).isNull();
        assertThat(body).doesNotContain("100-0000000000").doesNotContain(to);
        assertThat(balanceOf(jdbcClient, to)).isEqualTo("0");
    }

    @ParameterizedTest
    // 빈 값은 형식 오류, 그 밖의 잘못된 금액은 거부하는 곳(요청 검증·엔티티)과 상관없이 INVALID_AMOUNT 다
    @CsvSource(
            delimiter = '|',
            value = {
                "null                   | INVALID_REQUEST",
                "0                      | INVALID_AMOUNT",
                "-1000                  | INVALID_AMOUNT",
                "100.5                  | INVALID_AMOUNT",
                "10000000000000000000   | INVALID_AMOUNT",
                "1E+2147483647          | INVALID_AMOUNT"
            })
    void 잘못된_이체_금액은_400이고_두_계좌_모두_그대로다(String amount, String code) {
        String from = openAccount();
        String to = openAccount("김철수");
        deposit(from, "1000");

        expectTransfer(from, "{\"toAccountNumber\": \"%s\", \"amount\": %s}".formatted(to, amount), 400, code);
        assertThat(balanceOf(jdbcClient, from)).isEqualTo("1000");
        assertThat(balanceOf(jdbcClient, to)).isEqualTo("0");
    }

    @ParameterizedTest
    // %s 자리에 실제 받는 계좌번호가 들어간다
    @ValueSource(
            strings = {
                "{\"amount\": 300}",
                "{\"toAccountNumber\": \"%s\"}",
                // 위반이 여럿이고 코드가 다르면 형식 오류(INVALID_REQUEST)가 앞선다
                "{\"toAccountNumber\": \" \", \"amount\": 0}"
            })
    void 받는_계좌나_금액이_없으면_400_INVALID_REQUEST를_돌려준다(String bodyTemplate) {
        String from = openAccount();
        String to = openAccount("김철수");
        deposit(from, "1000");

        expectTransfer(from, bodyTemplate.formatted(to), 400, "INVALID_REQUEST");
        assertThat(balanceOf(jdbcClient, from)).isEqualTo("1000");
    }

    @Test
    void 거래_내역을_커서로_넘기면_최신_거래부터_빠짐없이_한_번씩_나온다() {
        String account = openAccount();
        String other = openAccount("김철수");
        deposit(account, "1000");
        expectWithdrawal(account, "{\"amount\": 300}", 200, "SUCCESS");
        expectTransfer(account, Map.of("toAccountNumber", other, "amount", 200), 200, "SUCCESS");
        expectTransfer(other, Map.of("toAccountNumber", account, "amount", 100), 200, "SUCCESS");

        String first = expectTransactions(account, "?size=3", 200, "SUCCESS");

        assertThat(JsonPath.<List<String>>read(first, "$.data.items[*].type"))
                .containsExactly("TRANSFER_IN", "TRANSFER_OUT", "WITHDRAWAL");
        assertThat(JsonPath.<List<Integer>>read(first, "$.data.items[*].amount"))
                .containsExactly(100, 200, 300);
        assertThat(JsonPath.<List<String>>read(first, "$.data.items[*].postedAt"))
                .allSatisfy(at -> assertThat(at).endsWith("Z"));
        // 거래번호는 내부 id 가 아니라 무작위 UUID 다(레슨 8a ⑤). 이체는 두 계좌에 같은 번호로 보인다
        List<String> transactionIds = JsonPath.read(first, "$.data.items[*].transactionId");
        assertThat(transactionIds).doesNotHaveDuplicates().allSatisfy(id -> assertThat(UUID.fromString(id))
                .isNotNull());
        assertThat(JsonPath.<String>read(
                        expectTransactions(other, "?size=1", 200, "SUCCESS"), "$.data.items[0].transactionId"))
                .isEqualTo(transactionIds.getFirst());
        String cursor = JsonPath.read(first, "$.data.nextCursor");
        assertThat(cursor).matches("[A-Za-z0-9_-]{50}");
        // 원장 줄 id·상대 계좌가 응답에 나가지 않는다
        assertThat(first).doesNotContain("\"id\"").doesNotContain(other);

        // 쪽을 넘기는 사이 새 거래가 들어와도 앞 쪽 거래가 다시 나오지 않는다
        deposit(account, "50");
        String second = expectTransactions(account, "?size=3&cursor=" + cursor, 200, "SUCCESS");

        assertThat(JsonPath.<List<String>>read(second, "$.data.items[*].type")).containsExactly("DEPOSIT");
        assertThat(JsonPath.<List<Integer>>read(second, "$.data.items[*].amount"))
                .containsExactly(1000);
        assertThat(JsonPath.<Object>read(second, "$.data.nextCursor")).isNull();
    }

    @Test
    void 거래가_없는_계좌는_빈_목록과_null_커서를_돌려준다() {
        String body = expectTransactions(openAccount(), "", 200, "SUCCESS");

        assertThat(JsonPath.<List<Object>>read(body, "$.data.items")).isEmpty();
        assertThat(JsonPath.<Object>read(body, "$.data.nextCursor")).isNull();
    }

    @Test
    void 다른_계좌에서_받은_커서를_쓰면_400_INVALID_CURSOR를_돌려준다() {
        String account = openAccount();
        String other = openAccount("김철수");
        deposit(account, "1000");
        deposit(account, "2000");
        deposit(other, "3000");
        String cursor = JsonPath.read(expectTransactions(account, "?size=1", 200, "SUCCESS"), "$.data.nextCursor");

        String body = expectTransactions(other, "?size=1&cursor=" + cursor, 400, "INVALID_CURSOR");

        assertThat(JsonPath.<String>read(body, "$.message")).isEqualTo("거래 내역을 처음부터 다시 조회해 주세요");
        assertThat(JsonPath.<Object>read(body, "$.data")).isNull();
        assertThat(body).doesNotContain(other).doesNotContain(cursor);
    }

    @ParameterizedTest
    // 빈 값, 원장 줄 id 를 그대로 넣은 값, Base64 가 아닌 값, 길이가 맞지 않는 값
    @ValueSource(strings = {"", "1", "123456789", "!!!", "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"})
    void 위조하거나_잘못된_커서는_400_INVALID_CURSOR를_돌려준다(String cursor) {
        String account = openAccount();
        deposit(account, "1000");

        expectTransactions(account, "?cursor=" + cursor, 400, "INVALID_CURSOR");
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "101", "abc"})
    void 쪽_크기가_1에서_100_사이가_아니면_400_INVALID_REQUEST를_돌려준다(String size) {
        String account = openAccount();

        expectTransactions(account, "?size=" + size, 400, "INVALID_REQUEST");
    }

    @Test
    void 없는_계좌의_거래_내역은_404_ACCOUNT_NOT_FOUND를_돌려준다() {
        String body = expectTransactions("100-9999999999", "", 404, "ACCOUNT_NOT_FOUND");

        assertThat(JsonPath.<Object>read(body, "$.data")).isNull();
        assertThat(body).doesNotContain("100-9999999999");
    }

    @Test
    void 정지하면_출금은_422_입금은_200이고_정지를_풀면_다시_출금된다() {
        String account = openAccount();
        deposit(account, "1000");

        String suspended = expectStatusChange(account, "suspend", 200, "SUCCESS");
        assertThat(JsonPath.<String>read(suspended, "$.data.status")).isEqualTo("SUSPENDED");
        expectWithdrawal(account, "{\"amount\": 100}", 422, "ACCOUNT_SUSPENDED");
        deposit(account, "500");

        String reactivated = expectStatusChange(account, "reactivate", 200, "SUCCESS");
        assertThat(JsonPath.<String>read(reactivated, "$.data.status")).isEqualTo("ACTIVE");
        expectWithdrawal(account, "{\"amount\": 100}", 200, "SUCCESS");
        assertThat(balanceOf(jdbcClient, account)).isEqualTo("1400");
    }

    @Test
    void 해지한_계좌는_입금도_이체_받기도_안_되지만_거래_내역은_볼_수_있다() {
        String account = openAccount();
        String sender = openAccount("김철수");
        deposit(account, "1000");
        expectWithdrawal(account, "{\"amount\": 1000}", 200, "SUCCESS");
        deposit(sender, "1000");

        String closed = expectStatusChange(account, "close", 200, "SUCCESS");

        assertThat(JsonPath.<String>read(closed, "$.data.status")).isEqualTo("CLOSED");
        expectDeposit(account, "{\"amount\": 100}", 422, "ACCOUNT_CLOSED");
        expectTransfer(sender, Map.of("toAccountNumber", account, "amount", 100), 422, "TRANSFER_RECEIVER_CLOSED");
        String history = expectTransactions(account, "", 200, "SUCCESS");
        assertThat(JsonPath.<List<String>>read(history, "$.data.items[*].type"))
                .containsExactly("WITHDRAWAL", "DEPOSIT");
    }

    @Test
    void 잔액이_남은_계좌를_해지하면_422_ACCOUNT_BALANCE_REMAINING이고_계좌는_그대로다() {
        String account = openAccount();
        deposit(account, "1");

        expectStatusChange(account, "close", 422, "ACCOUNT_BALANCE_REMAINING");
        expectWithdrawal(account, "{\"amount\": 1}", 200, "SUCCESS");
    }

    @ParameterizedTest
    // 정상 계좌를 정지 해제, 정지 계좌를 다시 정지, 정지 계좌를 해지(정지를 먼저 푼다), 해지 계좌를 정지 해제
    @CsvSource({"reactivate, ''", "suspend, suspend", "close, suspend", "reactivate, close"})
    void 허용하지_않는_상태_변경은_422_INVALID_STATUS_TRANSITION을_돌려준다(String action, String before) {
        String account = openAccount();
        if (!before.isEmpty()) {
            expectStatusChange(account, before, 200, "SUCCESS");
        }

        expectStatusChange(account, action, 422, "INVALID_STATUS_TRANSITION");
    }

    @ParameterizedTest
    @ValueSource(strings = {"suspend", "reactivate", "close"})
    void 없는_계좌의_상태를_바꾸면_404_ACCOUNT_NOT_FOUND이고_계좌번호가_응답에_없다(String action) {
        String body = expectStatusChange("100-9999999999", action, 404, "ACCOUNT_NOT_FOUND");

        assertThat(body).doesNotContain("100-9999999999");
    }

    @Test
    void 내역의_거래번호로_입금을_취소하면_잔액이_돌아가고_내역에_취소_줄이_생긴다() {
        String account = openAccount();
        deposit(account, "1000");
        String depositId = latestTransactionId(account);

        String body = expectCancel(account, depositId, 200, "SUCCESS");

        assertThat(JsonPath.<String>read(body, "$.data.account.accountNumber")).isEqualTo(account);
        assertThat(JsonPath.<Integer>read(body, "$.data.account.balance")).isZero();
        assertThat(JsonPath.<List<String>>read(expectTransactions(account, "", 200, "SUCCESS"), "$.data.items[*].type"))
                .containsExactly("DEPOSIT_CANCELED", "DEPOSIT");
        // 취소도 새 거래다. 이번 거래번호(내역의 취소 줄)와 취소한 원거래 번호를 따로 돌려준다
        assertThat(JsonPath.<String>read(body, "$.data.originalTransactionId")).isEqualTo(depositId);
        assertThat(JsonPath.<String>read(body, "$.data.postedAt")).isNotNull();
        assertThat(JsonPath.<String>read(body, "$.data.transactionId"))
                .isEqualTo(latestTransactionId(account))
                .isNotEqualTo(depositId);
    }

    @Test
    void 이체를_취소하면_보낸_계좌의_결과만_돌려주고_두_계좌_잔액이_돌아간다() {
        String sender = openAccount();
        String receiver = openAccount("김철수");
        deposit(sender, "1000");
        expectTransfer(sender, Map.of("toAccountNumber", receiver, "amount", 200), 200, "SUCCESS");

        String body = expectCancel(sender, latestTransactionId(sender), 200, "SUCCESS");

        assertThat(JsonPath.<Integer>read(body, "$.data.account.balance")).isEqualTo(1000);
        // 받은 사람의 계좌번호·잔액은 보낸 사람에게 보여 줄 정보가 아니다
        assertThat(body).doesNotContain(receiver);
        assertThat(balanceOf(jdbcClient, receiver)).isEqualTo("0");
    }

    @Test
    void 같은_거래를_다시_취소하면_422_TRANSACTION_ALREADY_CANCELED를_돌려준다() {
        String account = openAccount();
        deposit(account, "1000");
        String depositId = latestTransactionId(account);
        expectCancel(account, depositId, 200, "SUCCESS");

        expectCancel(account, depositId, 422, "TRANSACTION_ALREADY_CANCELED");
        assertThat(balanceOf(jdbcClient, account)).isEqualTo("0");
    }

    @Test
    void 받은_계좌가_이체를_취소하면_422_TRANSACTION_NOT_CANCELABLE를_돌려준다() {
        String sender = openAccount();
        String receiver = openAccount("김철수");
        deposit(sender, "1000");
        expectTransfer(sender, Map.of("toAccountNumber", receiver, "amount", 200), 200, "SUCCESS");

        expectCancel(receiver, latestTransactionId(receiver), 422, "TRANSACTION_NOT_CANCELABLE");
        assertThat(balanceOf(jdbcClient, receiver)).isEqualTo("200");
    }

    @Test
    void 다른_계좌의_거래번호나_없는_거래번호는_404_TRANSACTION_NOT_FOUND를_돌려준다() {
        String account = openAccount();
        String other = openAccount("김철수");
        deposit(other, "1000");

        expectCancel(account, latestTransactionId(other), 404, "TRANSACTION_NOT_FOUND");
        expectCancel(account, UUID.randomUUID().toString(), 404, "TRANSACTION_NOT_FOUND");
        assertThat(balanceOf(jdbcClient, other)).isEqualTo("1000");
    }

    @ParameterizedTest
    @ValueSource(strings = {"not-a-uuid", "123"})
    void 거래번호_형식이_틀리면_400_INVALID_REQUEST를_돌려준다(String transactionId) {
        expectCancel(openAccount(), transactionId, 400, "INVALID_REQUEST");
    }

    // JSON 값의 타입을 바꿔 받지 않는다(레슨 10). 전에는 숫자 123 이 예금주 이름 "123" 으로, 문자열 "1000" 이 금액으로 들어갔다
    // 타입이 틀린 JSON 은 형식 오류라 INVALID_REQUEST 다
    @ParameterizedTest
    @ValueSource(strings = {"{\"ownerName\": 123}", "{\"ownerName\": true}", "{\"ownerName\": 1.5}"})
    void 예금주_이름이_문자열이_아니면_400_INVALID_REQUEST이고_개설하지_않는다(String body) {
        expectOpen(body, 400, "INVALID_REQUEST");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {"{\"amount\": \"1000\"}", "{\"amount\": \"\"}", "{\"amount\": true}", "{\"amount\": [1000]}"})
    void 금액이_숫자가_아니면_400_INVALID_REQUEST이고_입금하지_않는다(String body) {
        String account = openAccount();

        expectDeposit(account, body, 400, "INVALID_REQUEST");
        assertThat(balanceOf(jdbcClient, account)).isEqualTo("0");
    }

    @Test
    void 받는_계좌번호가_문자열이_아니면_400_INVALID_REQUEST이고_이체하지_않는다() {
        String account = openAccount();
        deposit(account, "1000");

        expectTransfer(account, "{\"toAccountNumber\": 1000000001, \"amount\": 100}", 400, "INVALID_REQUEST");
        assertThat(balanceOf(jdbcClient, account)).isEqualTo("1000");
    }

    // 계좌번호로 볼 수 없는 값(규칙: ValidAccountNumber)은 DB 를 보기 전에 400 INVALID_ACCOUNT_NUMBER
    // 검증은 메서드마다 붙어 있어 한 곳만 빠져도 다른 곳으로는 안 잡힌다. 계좌번호를 받는 경로를 모두 본다
    // 아라비아-인도 숫자: 정규식 [0-9] 는 ASCII 숫자만 받는다
    @ParameterizedTest
    @ValueSource(
            strings = {
                "abc",
                "100-000000000a",
                "100-٠٠٠٠٠٠٠٠٠١",
                "100-0000000000-123456",
                "-",
                "--",
                "100--0000000001",
                "-100",
                "100-"
            })
    void 경로의_계좌번호_형식이_틀리면_400_INVALID_ACCOUNT_NUMBER(String accountNumber) {
        expectTransactions(accountNumber, "", 400, "INVALID_ACCOUNT_NUMBER");
        expectDeposit(accountNumber, Map.of("amount", 1000), 400, "INVALID_ACCOUNT_NUMBER");
        expectWithdrawal(accountNumber, Map.of("amount", 1000), 400, "INVALID_ACCOUNT_NUMBER");
        expectTransfer(
                accountNumber,
                Map.of("toAccountNumber", "100-0000000001", "amount", 1000),
                400,
                "INVALID_ACCOUNT_NUMBER");
        for (String action : List.of("suspend", "reactivate", "close")) {
            expectStatusChange(accountNumber, action, 400, "INVALID_ACCOUNT_NUMBER");
        }
        expectCancel(accountNumber, UUID.randomUUID().toString(), 400, "INVALID_ACCOUNT_NUMBER");
    }

    // 지금 발급 형식(100- + 10자리)과 달라도 계좌번호 모양이면 입구가 막지 않는다. 과거 형식·다른 은행 번호일 수 있다
    // 있는지는 계정계(DB)가 판단한다
    @ParameterizedTest
    @ValueSource(strings = {"100-123", "1000000000001", "3333-01-1234567"})
    void 발급_형식과_달라도_계좌번호_모양이면_DB가_판단해_없으면_404_ACCOUNT_NOT_FOUND(String accountNumber) {
        expectTransactions(accountNumber, "", 404, "ACCOUNT_NOT_FOUND");
    }

    // 지금 발급 형식(100- + 10자리)과 다른 실제 계좌(과거 형식 등). 발급 규칙은 조회 때 강제하지 않아 정상 거래된다
    @Test
    void 발급_형식과_다른_기존_계좌도_입금_출금_이체_내역이_정상_처리된다() {
        String legacy = insertCommittedAccount("3333-01-1234567");
        String current = openAccount();

        deposit(legacy, "1000");
        expectWithdrawal(legacy, Map.of("amount", 100), 200, "SUCCESS");
        expectTransfer(legacy, Map.of("toAccountNumber", current, "amount", 200), 200, "SUCCESS");
        expectTransfer(current, Map.of("toAccountNumber", legacy, "amount", 50), 200, "SUCCESS");

        assertThat(balanceOf(jdbcClient, legacy)).isEqualTo("750");
        assertThat(JsonPath.<List<String>>read(expectTransactions(legacy, "", 200, "SUCCESS"), "$.data.items[*].type"))
                .containsExactly("TRANSFER_IN", "TRANSFER_OUT", "WITHDRAWAL", "DEPOSIT");
    }

    @Test
    void 계좌번호_최대_길이는_DB_컬럼_길이와_같다() {
        // 입구가 더 길게 받으면 DB 오류(500), 더 짧게 받으면 저장된 계좌가 입구에서 막힌다
        assertThat(jdbcClient
                        .sql("SELECT character_maximum_length FROM information_schema.columns"
                                + " WHERE table_name = 'accounts' AND column_name = 'account_number'")
                        .query(Integer.class)
                        .single())
                .isEqualTo(ValidAccountNumber.MAX_LENGTH);
    }

    @Test
    void 받는_계좌번호_형식이_틀리면_400_INVALID_ACCOUNT_NUMBER이고_이체하지_않는다() {
        String account = openAccount();
        deposit(account, "1000");

        // 경로 계좌번호와 같은 정책이다
        for (String toAccountNumber : List.of("", " ", "abc", "100--0000000001", "1".repeat(21))) {
            expectTransfer(
                    account, Map.of("toAccountNumber", toAccountNumber, "amount", 100), 400, "INVALID_ACCOUNT_NUMBER");
        }
        assertThat(balanceOf(jdbcClient, account)).isEqualTo("1000");
    }

    // 스프링까지 오지 않고 Tomcat 이 먼저 막는 요청(경로의 NUL·깨진 UTF-8)도 같은 ApiResponse 형식이다(레슨 10 통과 기준)
    // 전에는 Tomcat 의 HTML 오류 페이지(서버 이름·버전이 든)가 나갔다
    @ParameterizedTest
    @ValueSource(strings = {"/api/accounts/100-%00/transactions", "/api/accounts/100-%FF%FE/transactions"})
    void Tomcat이_막는_잘못된_경로도_400_INVALID_REQUEST_JSON이다(String rawPath) {
        String body = restTestClient
                .get()
                .uri(URI.create(rawPath))
                .exchange()
                .expectStatus()
                .isBadRequest()
                .expectHeader()
                .contentTypeCompatibleWith(MediaType.APPLICATION_JSON)
                .expectBody(String.class)
                .returnResult()
                .getResponseBody();

        assertThat(JsonPath.<String>read(body, "$.code")).isEqualTo("INVALID_REQUEST");
        assertThat(body).doesNotContainIgnoringCase("tomcat");
    }

    @Test
    void Tomcat_오류와_스프링_MVC_오류의_응답_구조가_같다() {
        // 클라이언트는 어디서 거절됐는지 몰라도 같은 모양으로 읽는다
        String tomcat = restTestClient
                .get()
                .uri(URI.create("/api/accounts/100-%00/transactions"))
                .exchange()
                .expectBody(String.class)
                .returnResult()
                .getResponseBody();
        String spring = expectTransactions("abc", "", 400, "INVALID_ACCOUNT_NUMBER");

        Map<String, Object> tomcatJson = JsonPath.read(tomcat, "$");
        Map<String, Object> springJson = JsonPath.read(spring, "$");
        // JSON 키 순서는 계약이 아니라 집합으로 본다
        assertThat(tomcatJson.keySet()).containsExactlyInAnyOrderElementsOf(springJson.keySet());
        for (Map<String, Object> json : List.of(tomcatJson, springJson)) {
            assertThat(json.get("code")).isInstanceOf(String.class);
            assertThat(json.get("message")).isInstanceOf(String.class);
            assertThat(json.get("data")).isNull();
        }
    }

    // 요청마다 추적 ID 를 만들어 응답 헤더(X-Trace-Id)로 준다(레슨 10 사용자 결정: 모든 응답). 고객 문의 때 로그를 찾는 열쇠다
    @Test
    void 성공과_실패_응답_모두_요청마다_다른_추적_ID_헤더가_있다() {
        String account = openAccount();
        String success = traceIdOf(restTestClient.get().uri("/api/accounts/" + account + "/transactions"));
        String failure = traceIdOf(restTestClient.get().uri("/api/accounts/100-9999999999/transactions"));

        assertThat(UUID.fromString(success)).isNotNull();
        assertThat(UUID.fromString(failure)).isNotEqualTo(UUID.fromString(success));
    }

    @Test
    void 요청_중_남긴_로그에_그_요청의_추적_ID가_찍힌다(CapturedOutput output) {
        String account = openAccount();

        String traceId = traceIdOf(restTestClient
                .post()
                .uri("/api/accounts/" + account + "/withdrawals")
                .header(IDEMPOTENCY_KEY, newKey())
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("amount", 1000)));

        // 잔액 부족(업무 오류) 로그 줄에 이 요청의 추적 ID 가 있다. 사유를 붙이지 않은 거부는 UNSPECIFIED 로 남는다
        assertThat(lineWith(output, traceId, "code=")).contains("code=INSUFFICIENT_BALANCE", "reason=UNSPECIFIED");
    }

    // 거부 사유는 응답이 아니라 로그에 남긴다(레슨 10 사용자 결정). 응답은 code 와 고정 문구뿐이라 로그로 "왜"를 찾는다
    // 입력값(금액·이름)은 로그에 남기지 않는다. 개인정보이고, 로그를 보는 사람이 고객 입력을 알 필요가 없다
    @Test
    void 엔티티가_거부한_사유가_로그에_추적_ID와_함께_남고_입력값은_남지_않는다(CapturedOutput output) {
        String account = openAccount();

        EntityExchangeResult<String> fraction = rejected(restTestClient
                .post()
                .uri("/api/accounts/" + account + "/deposits")
                .header(IDEMPOTENCY_KEY, newKey())
                .contentType(MediaType.APPLICATION_JSON)
                .body("{\"amount\": 1234.5}"));
        // 보이는 글자는 다른 출력과 겹치지 않는 것으로 고른다. 로거가 폭 없는 공백을 지워도 이 글자는 남는다
        EntityExchangeResult<String> hiddenChar = rejected(restTestClient
                .post()
                .uri("/api/accounts")
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("ownerName", "검증\u200B전용이름")));

        assertThat(lineWith(output, traceIdOf(fraction), "code="))
                .contains("code=INVALID_AMOUNT", "reason=AMOUNT_HAS_FRACTION");
        assertThat(lineWith(output, traceIdOf(hiddenChar), "code="))
                .contains("code=INVALID_OWNER_NAME", "reason=OWNER_NAME_FORBIDDEN_CHARACTER");
        // 내부 사유는 응답에 나가지 않는다. 클라이언트는 code 로만 분기한다
        assertThat(fraction.getResponseBody())
                .contains("INVALID_AMOUNT")
                .doesNotContain("reason", RejectReason.AMOUNT_HAS_FRACTION.name());
        assertThat(hiddenChar.getResponseBody())
                .contains("INVALID_OWNER_NAME")
                .doesNotContain("reason", RejectReason.OWNER_NAME_FORBIDDEN_CHARACTER.name());
        assertThat(output.getOut()).doesNotContain("1234.5").doesNotContain("전용이름");
    }

    @Test
    void 요청_검증이_거부하면_필드와_제약_이름이_로그에_남는다(CapturedOutput output) {
        String account = openAccount();

        // 입력값은 추적 ID(UUID)에 우연히 나올 수 없는 모양으로 고른다('.' 포함, 하이픈 연속)
        String traceId = depositTraceId(account, "{\"amount\": -98765.4}");
        String pathTraceId = traceIdOf(restTestClient.get().uri("/api/accounts/100--98765/transactions"));
        String brokenJsonTraceId = depositTraceId(account, "{\"amount\": ");

        assertThat(lineWith(output, traceId, "code=")).contains("code=INVALID_AMOUNT", "amount:Positive");
        // 계좌번호(경로 변수)는 가장 민감한 입력이다. 필드·제약 이름만 남는다
        assertThat(lineWith(output, pathTraceId, "code="))
                .contains("code=INVALID_ACCOUNT_NUMBER", "accountNumber:ValidAccountNumber");
        // 형식 오류는 예외 클래스 이름만(메시지에는 입력 조각이 들어 있을 수 있다)
        assertThat(lineWith(output, brokenJsonTraceId, "request rejected"))
                .contains("status=400", "exception=HttpMessageNotReadableException");
        assertThat(output.getOut()).doesNotContain("-98765.4").doesNotContain("100--98765");
    }

    private String depositTraceId(String account, String body) {
        return traceIdOf(restTestClient
                .post()
                .uri("/api/accounts/" + account + "/deposits")
                .header(IDEMPOTENCY_KEY, newKey())
                .contentType(MediaType.APPLICATION_JSON)
                .body(body));
    }

    // 그 요청의 거부 로그. 거부 한 건에 한 줄만 남아야 한다(중복 로그는 집계·알림을 부풀린다)
    private static String lineWith(CapturedOutput output, String traceId, String keyword) {
        List<String> lines = output.getOut()
                .lines()
                .filter(line -> line.contains(traceId) && line.contains(keyword))
                .toList();
        assertThat(lines).as("rejection log for %s", traceId).hasSize(1);
        return lines.getFirst();
    }

    private static EntityExchangeResult<String> rejected(RestTestClient.RequestHeadersSpec<?> request) {
        return request.exchange()
                .expectStatus()
                .isBadRequest()
                .expectBody(String.class)
                .returnResult();
    }

    private static String traceIdOf(EntityExchangeResult<String> result) {
        return result.getResponseHeaders().getFirst("X-Trace-Id");
    }

    private String traceIdOf(RestTestClient.RequestHeadersSpec<?> request) {
        return request.exchange()
                .returnResult(String.class)
                .getResponseHeaders()
                .getFirst("X-Trace-Id");
    }

    private String latestTransactionId(String accountNumber) {
        return JsonPath.read(
                expectTransactions(accountNumber, "?size=1", 200, "SUCCESS"), "$.data.items[0].transactionId");
    }

    private String expectCancel(String accountNumber, String transactionId, int status, String code) {
        return expectResponse(
                restTestClient
                        .post()
                        .uri("/api/accounts/" + accountNumber + "/transactions/" + transactionId + "/cancel")
                        .header(IDEMPOTENCY_KEY, newKey()),
                status,
                code);
    }

    @Test
    void 입금_응답의_거래번호로_내역을_보지_않고_바로_취소한다() {
        String account = openAccount();
        String depositBody = expectDeposit(account, "{\"amount\": 1000}", 200, "SUCCESS");
        String depositId = JsonPath.read(depositBody, "$.data.transactionId");

        String body = expectCancel(account, depositId, 200, "SUCCESS");

        assertThat(JsonPath.<String>read(body, "$.data.originalTransactionId")).isEqualTo(depositId);
        assertThat(balanceOf(jdbcClient, account)).isEqualTo("0");
    }

    @Test
    void 같은_멱등키로_취소를_다시_보내면_원거래_번호까지_같은_응답이다() {
        String account = openAccount();
        deposit(account, "1000");
        String uri = "/api/accounts/" + account + "/transactions/" + latestTransactionId(account) + "/cancel";
        String key = newKey();

        String first = expectResponse(restTestClient.post().uri(uri).header(IDEMPOTENCY_KEY, key), 200, "SUCCESS");
        String retry = expectResponse(restTestClient.post().uri(uri).header(IDEMPOTENCY_KEY, key), 200, "SUCCESS");

        assertThat(retry).isEqualTo(first);
        assertThat(balanceOf(jdbcClient, account)).isEqualTo("0");
    }

    @Test
    void 같은_멱등키로_입금을_다시_보내면_같은_응답이고_한_번만_입금된다() {
        // 응답을 못 받은 클라이언트가 같은 요청을 다시 보내는 상황(레슨 9)
        String account = openAccount();
        String key = newKey();
        String uri = "/api/accounts/" + account + "/deposits";

        String first = expectPost(uri, key, Map.of("amount", 1000), 200, "SUCCESS");
        String retry = expectPost(uri, key, Map.of("amount", 1000), 200, "SUCCESS");

        assertThat(retry).isEqualTo(first);
        assertThat(balanceOf(jdbcClient, account)).isEqualTo("1000");
    }

    @Test
    void 같은_멱등키로_금액을_바꿔_보내면_422_IDEMPOTENCY_KEY_REUSED를_돌려준다() {
        String account = openAccount();
        String key = newKey();
        String uri = "/api/accounts/" + account + "/withdrawals";
        deposit(account, "10000");
        expectPost(uri, key, Map.of("amount", 1000), 200, "SUCCESS");

        expectPost(uri, key, Map.of("amount", 2000), 422, "IDEMPOTENCY_KEY_REUSED");
        assertThat(balanceOf(jdbcClient, account)).isEqualTo("9000");
    }

    @ParameterizedTest
    @ValueSource(strings = {"deposits", "withdrawals", "transfers"})
    void 멱등키_없이_돈이_움직이는_요청을_보내면_400_INVALID_REQUEST이고_처리하지_않는다(String action) {
        String account = openAccount();
        String other = openAccount("김철수");
        deposit(account, "1000");

        expectResponse(
                restTestClient
                        .post()
                        .uri("/api/accounts/" + account + "/" + action)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(Map.of("amount", 100, "toAccountNumber", other)),
                400,
                "INVALID_REQUEST");
        assertThat(balanceOf(jdbcClient, account)).isEqualTo("1000");
    }

    @Test
    void 멱등키_없이_취소하면_400_INVALID_REQUEST이고_취소하지_않는다() {
        String account = openAccount();
        deposit(account, "1000");

        expectResponse(
                restTestClient
                        .post()
                        .uri("/api/accounts/" + account + "/transactions/" + latestTransactionId(account) + "/cancel"),
                400,
                "INVALID_REQUEST");
        assertThat(balanceOf(jdbcClient, account)).isEqualTo("1000");
    }

    // 키는 영문·숫자·하이픈·밑줄 1~255자. 공백만 있거나 너무 길면 서로 다른 클라이언트가 키를 우연히 같이 쓰거나 저장이 실패한다
    @ParameterizedTest
    @MethodSource("badIdempotencyKeys")
    void 멱등키_형식이_틀리면_400_INVALID_REQUEST이고_처리하지_않는다(String key) {
        String account = openAccount();

        expectPost("/api/accounts/" + account + "/deposits", key, Map.of("amount", 1000), 400, "INVALID_REQUEST");
        assertThat(balanceOf(jdbcClient, account)).isEqualTo("0");
    }

    static List<String> badIdempotencyKeys() {
        return List.of(" ", "a b", "a:b", "a".repeat(256));
    }

    // 계좌 개설 API 는 지금 형식으로만 발급해, 다른 형식의 기존 계좌는 SQL 로 넣는다. 앱 계정은 계좌 INSERT 권한이 있다(V11)
    // 테스트 트랜잭션 밖이라 커밋해야 HTTP 요청에서 보인다
    private String insertCommittedAccount(String accountNumber) {
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> jdbcClient
                .sql("INSERT INTO accounts (account_number, owner_name, status, opened_at)"
                        + " VALUES (:no, '홍길동', 'ACTIVE', now())")
                .param("no", accountNumber)
                .update());
        createdAccountNumbers.add(accountNumber);
        return accountNumber;
    }

    private String openAccount() {
        return openAccount("홍길동");
    }

    private String openAccount(String ownerName) {
        String accountNumber =
                JsonPath.read(expectOpen(Map.of("ownerName", ownerName), 201, "SUCCESS"), "$.data.accountNumber");
        createdAccountNumbers.add(accountNumber);
        return accountNumber;
    }

    // 준비 단계 입금. 금액이 long 을 넘는 경우도 있어 문자열로 받는다
    private void deposit(String accountNumber, String amount) {
        expectDeposit(accountNumber, "{\"amount\": " + amount + "}", 200, "SUCCESS");
    }

    private String expectOpen(Object body, int status, String code) {
        return expectPost("/api/accounts", body, status, code);
    }

    private String expectDeposit(String accountNumber, Object body, int status, String code) {
        return expectPost("/api/accounts/" + accountNumber + "/deposits", body, status, code);
    }

    private String expectWithdrawal(String accountNumber, Object body, int status, String code) {
        return expectPost("/api/accounts/" + accountNumber + "/withdrawals", body, status, code);
    }

    private String expectTransfer(String from, Object body, int status, String code) {
        return expectPost("/api/accounts/" + from + "/transfers", body, status, code);
    }

    // query 는 "?size=3&cursor=..." 모양. 커서는 Base64URL 이라 인코딩 없이 붙인다
    private String expectTransactions(String accountNumber, String query, int status, String code) {
        return expectResponse(
                restTestClient.get().uri("/api/accounts/" + accountNumber + "/transactions" + query), status, code);
    }

    // action: suspend, reactivate, close. 본문 없는 POST 다
    private String expectStatusChange(String accountNumber, String action, int status, String code) {
        return expectResponse(restTestClient.post().uri("/api/accounts/" + accountNumber + "/" + action), status, code);
    }

    // body 는 Map 이나 JSON 문자열을 받는다(null 금액은 Map.of 로 만들 수 없다)
    // 돈이 움직이는 요청은 멱등키가 필수다(레슨 9). 요청마다 새 키를 붙인다(개설에는 쓰이지 않는다)
    private String expectPost(String uri, Object body, int status, String code) {
        return expectPost(uri, newKey(), body, status, code);
    }

    private String expectPost(String uri, String idempotencyKey, Object body, int status, String code) {
        return expectResponse(
                restTestClient
                        .post()
                        .uri(uri)
                        .header(IDEMPOTENCY_KEY, idempotencyKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(body),
                status,
                code);
    }

    private static String newKey() {
        return UUID.randomUUID().toString();
    }

    // 모든 응답(성공·오류)은 ApiResponse 라 code 로 결과를 확인한다. 본문을 돌려줘 테스트가 나머지를 본다
    private String expectResponse(RestTestClient.RequestHeadersSpec<?> request, int status, String code) {
        String response = request.exchange()
                .expectStatus()
                .isEqualTo(status)
                .expectBody(String.class)
                .returnResult()
                .getResponseBody();
        assertThat(JsonPath.<String>read(response, "$.code")).isEqualTo(code);
        return response;
    }
}
