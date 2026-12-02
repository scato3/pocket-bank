package com.pocketbank.account.domain;

import static com.pocketbank.TestIdempotencyKeys.newKey;
import static com.pocketbank.shared.BusinessErrorAssertions.assertRejected;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.pocketbank.TestcontainersConfiguration;
import com.pocketbank.account.AccountResult;
import com.pocketbank.account.AccountStatus;
import com.pocketbank.account.TransactionResult;
import com.pocketbank.account.domain.IdempotencyStore.Scope;
import com.pocketbank.shared.ErrorCode;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;

// 한 트랜잭션 안에서 본다(테스트 트랜잭션이 롤백한다). 같은 키 동시 요청은 IdempotencyStoreConcurrencyTest
// 결과의 거래번호는 원장 전표를 가리켜야 해서(FK) 실제 입금·취소로 만든 결과를 쓴다
@DataJpaTest
@Import(AccountDomainTestConfig.class)
class IdempotencyStoreTest {

    private static final Deposit REQUEST = new Deposit("100-0000000001", "1000");

    @Autowired
    IdempotencyStore idempotencyStore;

    @Autowired
    AccountService accountService;

    @Autowired
    JdbcClient jdbcClient;

    TransactionResult deposit;
    TransactionResult transfer;
    TransactionResult cancel;

    // V14 이전 모양으로 넣은 행. 앱 계정은 result 를 넣을 수 없어 소유자 접속으로 넣고, 그래서 커밋돼 따로 지운다
    final List<String> legacyKeys = new ArrayList<>();

    @BeforeEach
    void 원장에_입금_이체_취소를_남긴다() {
        String account = accountService.open("홍길동").accountNumber();
        String receiver = accountService.open("김철수").accountNumber();
        deposit = accountService.deposit(newKey(), account, new BigDecimal("1000"));
        transfer = accountService.transfer(newKey(), account, receiver, new BigDecimal("300"));
        TransactionResult second = accountService.deposit(newKey(), account, new BigDecimal("700"));
        cancel = accountService.cancel(newKey(), account, second.transactionId());
    }

    @AfterEach
    void 넣은_예전_기록_지우기() {
        legacyKeys.forEach(key -> owner().sql("DELETE FROM idempotency_records WHERE idempotency_key = :key")
                .param("key", key)
                .update());
    }

    @Test
    void 처음_보는_키는_선점되고_결과를_채운_뒤_같은_키로_오면_그_결과를_돌려준다() {
        assertThat(idempotencyStore.claim(Scope.DEPOSIT, "key-1", REQUEST)).isEmpty();
        idempotencyStore.complete(Scope.DEPOSIT, "key-1", deposit);

        assertThat(idempotencyStore.claim(Scope.DEPOSIT, "key-1", REQUEST)).contains(deposit);
    }

    @Test
    void 취소_결과는_원거래_번호까지_그대로_돌려준다() {
        idempotencyStore.claim(Scope.CANCEL, "key-2", REQUEST);
        idempotencyStore.complete(Scope.CANCEL, "key-2", cancel);

        assertThat(idempotencyStore.claim(Scope.CANCEL, "key-2", REQUEST)).contains(cancel);
    }

    @Test
    void 결과는_정형_컬럼에만_저장하고_JSON_칸은_비워_둔다() {
        idempotencyStore.claim(Scope.DEPOSIT, "key-3", REQUEST);
        idempotencyStore.complete(Scope.DEPOSIT, "key-3", deposit);

        assertThat(jdbcClient
                        .sql(
                                "SELECT result IS NULL AND transaction_id = :id AND balance_after = 1000"
                                        + " AND account_status = 'ACTIVE' FROM idempotency_records WHERE idempotency_key = 'key-3'")
                        .param("id", deposit.transactionId())
                        .query(Boolean.class)
                        .single())
                .isTrue();
    }

    @Test
    void 저장된_스냅샷은_원장의_값과_같다() {
        // FK 는 거래번호가 원장에 있다는 것만 보장한다. 서비스가 입금·이체·취소하며 남긴 기록을 원장과 맞춰 본다
        // 기장 시각, 원거래 번호, 작업과 전표 종류, 그 전표에 스냅샷 계좌의 줄이 있는지(이체는 보낸 계좌)
        assertThat(jdbcClient
                        .sql(
                                "SELECT COUNT(*) FROM idempotency_records r JOIN journal_entries e ON e.public_id = r.transaction_id"
                                        + " LEFT JOIN journal_entries o ON o.id = e.reversal_of"
                                        + " WHERE r.posted_at = e.posted_at"
                                        + " AND r.original_transaction_id IS NOT DISTINCT FROM o.public_id"
                                        + " AND e.entry_type = CASE r.scope WHEN 'CANCEL' THEN 'REVERSAL' ELSE r.scope END"
                                        + " AND EXISTS (SELECT 1 FROM journal_lines l JOIN accounts a ON a.id = l.account_id"
                                        + " WHERE l.journal_entry_id = e.id AND a.account_number = r.account_number)"
                                        + " AND r.transaction_id IN (:ids)")
                        .param(
                                "ids",
                                List.of(deposit.transactionId(), transfer.transactionId(), cancel.transactionId()))
                        .query(Long.class)
                        .single())
                .isEqualTo(3L);
        assertThat(cancel.originalTransactionId()).isNotNull();
    }

    @Test
    void 같은_키에_내용이_다르면_IDEMPOTENCY_KEY_REUSED() {
        // 금액이나 계좌가 다른 요청에 앞 결과를 돌려주면 클라이언트는 처리된 줄 안다
        idempotencyStore.claim(Scope.DEPOSIT, "key-4", REQUEST);
        idempotencyStore.complete(Scope.DEPOSIT, "key-4", deposit);

        assertRejected(
                () -> idempotencyStore.claim(Scope.DEPOSIT, "key-4", new Deposit("100-0000000001", "2000")),
                ErrorCode.IDEMPOTENCY_KEY_REUSED);
    }

    @Test
    void 작업이_다르면_같은_키도_새로_선점된다() {
        idempotencyStore.claim(Scope.DEPOSIT, "key-5", REQUEST);
        idempotencyStore.complete(Scope.DEPOSIT, "key-5", deposit);

        assertThat(idempotencyStore.claim(Scope.WITHDRAWAL, "key-5", REQUEST)).isEmpty();
    }

    @Test
    void 이미_채운_결과는_다시_채울_수_없다() {
        // 컬럼 UPDATE 권한만으로는 덮어쓰기를 못 막는다. 채울 때 비어 있는 행만 고른다
        idempotencyStore.claim(Scope.DEPOSIT, "key-6", REQUEST);
        idempotencyStore.complete(Scope.DEPOSIT, "key-6", deposit);

        assertThatThrownBy(() -> idempotencyStore.complete(Scope.DEPOSIT, "key-6", deposit))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void 결과_없이_남은_기록은_서버_오류다() {
        // 선점과 결과 채우기는 같은 트랜잭션이라 정상이면 생기지 않는다. 생겼다면 버그라 처리하지도 재생하지도 않는다
        insertLegacy(Scope.DEPOSIT, "key-7", null);

        assertThatThrownBy(() -> idempotencyStore.claim(Scope.DEPOSIT, "key-7", REQUEST))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void 취소_결과에_원거래_번호가_없으면_DB가_거부한다() {
        idempotencyStore.claim(Scope.CANCEL, "key-8", REQUEST);

        assertThatThrownBy(() -> idempotencyStore.complete(
                        Scope.CANCEL,
                        "key-8",
                        new TransactionResult(cancel.transactionId(), null, cancel.postedAt(), cancel.account())))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("ck_idempotency_records_result_state");
    }

    @Test
    void 취소가_아닌_결과에_원거래_번호가_있으면_DB가_거부한다() {
        idempotencyStore.claim(Scope.DEPOSIT, "key-9", REQUEST);

        assertThatThrownBy(() -> idempotencyStore.complete(Scope.DEPOSIT, "key-9", cancel))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("ck_idempotency_records_result_state");
    }

    @Test
    void 원장에_없는_거래번호는_DB가_거부한다() {
        idempotencyStore.claim(Scope.DEPOSIT, "key-10", REQUEST);

        assertThatThrownBy(() -> idempotencyStore.complete(
                        Scope.DEPOSIT,
                        "key-10",
                        new TransactionResult(UUID.randomUUID(), null, deposit.postedAt(), deposit.account())))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("fk_idempotency_records_transaction");
    }

    @Test
    void 거래번호나_거래_시각이_없는_결과는_DB가_거부한다() {
        idempotencyStore.claim(Scope.DEPOSIT, "key-11", REQUEST);

        assertThatThrownBy(() -> idempotencyStore.complete(
                        Scope.DEPOSIT,
                        "key-11",
                        new TransactionResult(deposit.transactionId(), null, null, deposit.account())))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void V14_이전_JSON_기록은_계좌_결과만_돌려준다() {
        // V14 이전에는 계좌 결과(AccountResult)만 JSON 으로 저장했다. 같은 키로 다시 온 요청이 500 이 되면 안 된다
        insertLegacy(
                Scope.DEPOSIT,
                "key-12",
                "{\"accountNumber\":\"100-0000000001\",\"ownerName\":\"홍길동\",\"balance\":1000,"
                        + "\"status\":\"ACTIVE\",\"openedAt\":\"2026-12-01T00:00:00Z\"}");

        assertThat(idempotencyStore.claim(Scope.DEPOSIT, "key-12", REQUEST))
                .contains(new TransactionResult(
                        null,
                        null,
                        null,
                        new AccountResult(
                                "100-0000000001",
                                "홍길동",
                                new BigDecimal("1000"),
                                AccountStatus.ACTIVE,
                                Instant.parse("2026-12-01T00:00:00Z"))));
    }

    @ParameterizedTest
    @ValueSource(strings = {"[]", "\"x\"", "{\"unknown\":1}", "{\"accountNumber\":\"100-0000000001\"}"})
    void 알아볼_수_없는_예전_JSON_기록은_돌려주지_않고_서버_오류다(String stored) {
        // 모르는 필드를 무시하는 mapper 라 그냥 읽으면 빈 결과가 조용히 응답으로 나간다
        insertLegacy(Scope.DEPOSIT, "key-13", stored);

        assertThatThrownBy(() -> idempotencyStore.claim(Scope.DEPOSIT, "key-13", REQUEST))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void 거래_결과에는_계좌가_반드시_있다() {
        assertThatThrownBy(() -> new TransactionResult(deposit.transactionId(), null, deposit.postedAt(), null))
                .isInstanceOf(NullPointerException.class);
    }

    @Test
    void 값을_이어_붙이면_같아지는_두_요청도_해시는_다르다() {
        // "a|b" + "c" 와 "a" + "b|c" 는 구분자로 이어 붙이면 둘 다 "a|b|c" 다
        assertThat(IdempotencyStore.hash(new Deposit("a|b", "c")))
                .isNotEqualTo(IdempotencyStore.hash(new Deposit("a", "b|c")));
    }

    @ParameterizedTest
    @EnumSource(Scope.class)
    void 코드의_작업은_모두_DB가_허용한다(Scope scope) {
        // 값을 더하고 ck_idempotency_records_scope 마이그레이션을 빠뜨리면 여기서 잡힌다
        assertThat(idempotencyStore.claim(scope, "key-14", new Deposit("100-0000000001", "1")))
                .isEmpty();
    }

    private void insertLegacy(Scope scope, String key, String result) {
        legacyKeys.add(key);
        owner().sql("INSERT INTO idempotency_records (scope, idempotency_key, request_hash, result, created_at)"
                        + " VALUES (:scope, :key, :hash, CAST(:result AS JSONB), :createdAt)")
                .param("scope", scope.name())
                .param("key", key)
                .param("hash", IdempotencyStore.hash(REQUEST))
                .param("result", result)
                .param("createdAt", OffsetDateTime.now())
                .update();
    }

    private static JdbcClient owner() {
        return JdbcClient.create(TestcontainersConfiguration.ownerDataSource());
    }

    // 테스트용 요청 내용. 실제 작업별 record 는 서비스에 둔다
    private record Deposit(String accountNumber, String amount) {}
}
