package com.pocketbank.account.domain;

import static com.pocketbank.shared.BusinessErrorAssertions.assertRejected;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.pocketbank.account.AccountResult;
import com.pocketbank.account.AccountStatus;
import com.pocketbank.account.domain.IdempotencyStore.Scope;
import com.pocketbank.shared.ErrorCode;
import java.math.BigDecimal;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

// 한 트랜잭션 안에서 본다(테스트 트랜잭션이 롤백한다). 같은 키 동시 요청은 IdempotencyStoreConcurrencyTest
@DataJpaTest
@Import(AccountDomainTestConfig.class)
class IdempotencyStoreTest {

    private static final AccountResult RESULT = new AccountResult(
            "100-0000000001",
            "홍길동",
            new BigDecimal("1000"),
            AccountStatus.ACTIVE,
            Instant.parse("2026-12-01T00:00:00Z"));

    @Autowired
    IdempotencyStore idempotencyStore;

    @Autowired
    JdbcClient jdbcClient;

    @Test
    void 처음_보는_키는_선점되고_결과를_채운_뒤_같은_키로_오면_그_결과를_돌려준다() {
        assertThat(idempotencyStore.claim(Scope.DEPOSIT, "key-1", new Deposit("100-0000000001", "1000")))
                .isEmpty();
        idempotencyStore.complete(Scope.DEPOSIT, "key-1", RESULT);

        assertThat(idempotencyStore.claim(Scope.DEPOSIT, "key-1", new Deposit("100-0000000001", "1000")))
                .contains(RESULT);
    }

    @Test
    void 같은_키에_내용이_다르면_IDEMPOTENCY_KEY_REUSED() {
        // 금액이나 계좌가 다른 요청에 앞 결과를 돌려주면 클라이언트는 처리된 줄 안다
        idempotencyStore.claim(Scope.DEPOSIT, "key-2", new Deposit("100-0000000001", "1000"));
        idempotencyStore.complete(Scope.DEPOSIT, "key-2", RESULT);

        assertRejected(
                () -> idempotencyStore.claim(Scope.DEPOSIT, "key-2", new Deposit("100-0000000001", "2000")),
                ErrorCode.IDEMPOTENCY_KEY_REUSED);
    }

    @Test
    void 작업이_다르면_같은_키도_새로_선점된다() {
        idempotencyStore.claim(Scope.DEPOSIT, "key-3", new Deposit("100-0000000001", "1000"));
        idempotencyStore.complete(Scope.DEPOSIT, "key-3", RESULT);

        assertThat(idempotencyStore.claim(Scope.WITHDRAWAL, "key-3", new Deposit("100-0000000001", "1000")))
                .isEmpty();
    }

    @Test
    void 이미_채운_결과는_다시_채울_수_없다() {
        // 앱 계정의 UPDATE(result) 권한만으로는 덮어쓰기를 못 막는다. 채울 때 비어 있는 행만 고른다
        idempotencyStore.claim(Scope.DEPOSIT, "key-4", new Deposit("100-0000000001", "1000"));
        idempotencyStore.complete(Scope.DEPOSIT, "key-4", RESULT);

        assertThatThrownBy(() -> idempotencyStore.complete(Scope.DEPOSIT, "key-4", RESULT))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void 결과_없이_남은_기록은_서버_오류다() {
        // 선점과 결과 채우기는 같은 트랜잭션이라 정상이면 생기지 않는다. 생겼다면 버그라 처리하지도 재생하지도 않는다
        jdbcClient
                .sql("INSERT INTO idempotency_records (scope, idempotency_key, request_hash, created_at)"
                        + " VALUES ('DEPOSIT', 'key-5', :hash, now())")
                .param("hash", IdempotencyStore.hash(new Deposit("100-0000000001", "1000")))
                .update();

        assertThatThrownBy(() -> idempotencyStore.claim(Scope.DEPOSIT, "key-5", new Deposit("100-0000000001", "1000")))
                .isInstanceOf(IllegalStateException.class);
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
        assertThat(idempotencyStore.claim(scope, "key-6", new Deposit("100-0000000001", "1")))
                .isEmpty();
    }

    // 테스트용 요청 내용. 실제 작업별 record 는 서비스에 둔다(③)
    private record Deposit(String accountNumber, String amount) {}
}
