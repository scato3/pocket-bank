package com.pocketbank.account.domain;

import static com.pocketbank.TestCustomers.CUSTOMER;
import static org.assertj.core.api.Assertions.assertThat;

import com.pocketbank.TestcontainersConfiguration;
import jakarta.persistence.EntityManager;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

// 리포지토리와 엔티티가 public 이 아니라 domain 패키지에 둔다
// 테스트 계좌번호는 "T-"로 시작해 실제 발급 형식("100-…")과 구분한다
@DataJpaTest
@Import(AccountDomainTestConfig.class)
class AccountRepositoryTest {

    @Autowired
    AccountRepository accountRepository;

    @Autowired
    EntityManager entityManager;

    // 임베디드 DB(H2 등)가 의존성으로 들어와 슬라이스 테스트의 DataSource 가 조용히 바뀌는 경우를 잡는다(막는 설정은 src/test/resources/application.properties)
    @Test
    void 테스트_DB는_Testcontainers_PostgreSQL이다(@Autowired DataSource dataSource) throws SQLException {
        try (Connection connection = dataSource.getConnection()) {
            assertThat(connection.getMetaData().getDatabaseProductName()).isEqualTo("PostgreSQL");
            assertThat(connection.getMetaData().getURL()).isEqualTo(TestcontainersConfiguration.jdbcUrl());
        }
    }

    @Test
    void 시퀀스는_호출할_때마다_더_큰_번호를_준다() {
        long first = accountRepository.nextAccountSequence();
        long second = accountRepository.nextAccountSequence();

        // 시퀀스는 롤백돼도 되돌아가지 않아 테스트 순서와 상관없이 증가만 한다
        assertThat(second).isGreaterThan(first);
    }

    @Test
    void 시퀀스_최댓값은_계좌번호_형식의_최댓값과_같다() {
        Object maxValue = entityManager
                .createNativeQuery("SELECT max_value FROM pg_sequences WHERE sequencename = 'account_number_seq'")
                .getSingleResult();

        assertThat(((Number) maxValue).longValue()).isEqualTo(AccountNumber.MAX_SEQUENCE);
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void 트랜잭션_밖에서도_시퀀스_번호를_받을_수_있다() {
        assertThat(accountRepository.nextAccountSequence()).isPositive();
    }

    @Test
    void 저장한_계좌를_다시_읽으면_개설_시각까지_그대로다() {
        // Instant.now() 는 실제로 나노초까지 준다
        Instant openedAt = Instant.parse("2026-11-17T01:02:03.123456789Z");
        AccountEntity account = AccountEntity.open("T-0000000001", CUSTOMER, "홍길동", openedAt);
        accountRepository.save(account);

        // clear 를 안 하면 아래 조회가 DB 가 아니라 1차 캐시의 같은 객체를 돌려줘서, 저장된 값을 확인할 수 없다
        entityManager.flush();
        entityManager.clear();

        AccountEntity found =
                accountRepository.findByAccountNumber("T-0000000001").orElseThrow();

        assertThat(found.getOpenedAt()).isEqualTo(account.getOpenedAt());
        assertThat(found.getOpenedAt()).isEqualTo(Instant.parse("2026-11-17T01:02:03.123456Z"));
        assertThat(found.getBalance()).isEqualByComparingTo("0");
    }
}
