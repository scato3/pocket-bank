package com.pocketbank.account;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.pocketbank.TestcontainersConfiguration;
import java.math.BigDecimal;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.jdbc.test.autoconfigure.JdbcTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;

// accounts 테이블의 DB 제약을 SQL 로 직접 검증한다
// 왜 앱 코드가 아니라 DB 에서 막나: 앱 코드 검사는 동시 요청·배치·수동 SQL 을 막지 못한다. DB 제약은 어떤 경로로 들어와도 막는다
// @JdbcTest: DB 관련 설정(DataSource, Flyway, JdbcClient)만 띄우는 슬라이스 테스트. 앱 전체보다 빠르다
//   테스트 메서드마다 트랜잭션을 열고 끝나면 롤백한다 → 테스트가 넣은 데이터가 다음 테스트에 남지 않는다
//   (같은 트랜잭션 안이라, 앱 설정 auto-commit:false 여도 첫 insert 가 두 번째 insert 에 보인다)
@JdbcTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE) // 기본값은 H2 로 바꿔치기. NONE = 바꾸지 말 것
@Import(TestcontainersConfiguration.class) // 실제 PostgreSQL 컨테이너 사용
class AccountTableConstraintTest {

    @Autowired
    JdbcClient jdbcClient; // 엔티티 없이 SQL 을 실행하는 도구

    @Test
    void 같은_계좌번호로_두_번_저장하면_DB가_거부한다() {
        insertAccount("T-0000000001", "0", "ACTIVE"); // 첫 번째는 성공

        // 두 번째 같은 번호: 유니크 제약이 없으면 그대로 저장되어 계좌번호 하나에 계좌 두 개가 생긴다
        assertThatThrownBy(() -> insertAccount("T-0000000001", "0", "ACTIVE"))
                .isInstanceOf(DuplicateKeyException.class) // 중복 키 오류로 좁힌다 (다른 이유의 실패와 구분)
                .hasMessageContaining("uq_accounts_account_number"); // 어느 제약이 막았는지까지 확인
    }

    @Test
    void 잔액이_음수인_계좌는_DB가_거부한다() {
        // 잔액 확인 코드에 버그가 있어도 마지막 방어선인 DB 가 음수 잔액을 막아야 한다
        assertThatThrownBy(() -> insertAccount("T-0000000002", "-1", "ACTIVE"))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("ck_accounts_balance_non_negative"); // not null 등 다른 제약 위반이면 실패
    }

    @Test
    void 정의되지_않은_상태값은_DB가_거부한다() {
        // enum 에 없는 문자열(오타 "ACTIV")이 수동 SQL 로 들어오면, 나중에 JPA 가 읽을 때 오류가 난다
        assertThatThrownBy(() -> insertAccount("T-0000000003", "0", "ACTIV"))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("ck_accounts_status");
    }

    @Test
    void 잔액을_지정하지_않으면_0으로_저장된다() {
        // balance 컬럼을 빼고 넣는다 → DB 기본값(default 0)이 들어가는지 확인
        jdbcClient
                .sql("INSERT INTO accounts (account_number, owner_name, status, opened_at)"
                        + " VALUES ('T-0000000004', '홍길동', 'ACTIVE', now())")
                .update();

        BigDecimal balance = jdbcClient
                .sql("SELECT balance FROM accounts WHERE account_number = 'T-0000000004'")
                .query(BigDecimal.class) // numeric → BigDecimal 로 읽는다 (double 로 읽으면 금액 오차 가능)
                .single();
        assertThat(balance)
                .isEqualByComparingTo("0"); // BigDecimal 은 equals 대신 compareTo 로 비교 (0 과 0.00 은 equals 가 false)
    }

    // 계좌 한 행을 SQL 로 넣는다. 테스트마다 바꾸는 값(계좌번호·잔액·상태)만 파라미터로 받는다
    private void insertAccount(String accountNumber, String balance, String status) {
        jdbcClient
                .sql("INSERT INTO accounts (account_number, owner_name, balance, status, opened_at)"
                        // CAST: 파라미터가 문자열이라 numeric 으로 바꿔 줘야 한다 (안 하면 "numeric 컬럼에 varchar" 타입 오류)
                        // 금액을 문자열로 넘기는 이유: double 을 거치지 않고 정확한 10진수 그대로 전달하려고
                        + " VALUES (:no, '홍길동', CAST(:balance AS NUMERIC), :status, now())")
                .param("no", accountNumber)
                .param("balance", balance)
                .param("status", status)
                .update();
    }
}
