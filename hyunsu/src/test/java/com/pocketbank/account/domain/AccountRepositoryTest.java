package com.pocketbank.account.domain;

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

// domain 패키지에 둔 이유: 리포지토리와 엔티티가 public 이 아니다
// 테스트 계좌번호는 "T-"로 시작해 실제 발급 형식("100-…")과 구분한다
@DataJpaTest
@Import(TestcontainersConfiguration.class)
class AccountRepositoryTest {

    // 테스트 클래스는 필드 주입이 관례다 (운영 코드는 생성자 주입)
    @Autowired
    AccountRepository accountRepository;

    @Autowired
    EntityManager entityManager;

    // DB 슬라이스 테스트(@DataJpaTest·@JdbcTest)에 @AutoConfigureTestDatabase 를 두지 않는다. 기본값(NON_TEST)은
    // @ServiceConnection 컨테이너를 테스트 DB 로 보고 바꾸지 않는다(확인: Boot 4.1.2 소스의 Replace.NON_TEST 설명)
    // 두 슬라이스는 같은 경로로 DB 를 고르므로 여기 한 곳에서 확인한다. 지금은 임베디드 DB 가 클래스패스에 없어 교체가
    // 시도되면 컨텍스트가 먼저 실패한다. 이 테스트는 나중에 H2 같은 임베디드 DB 가 의존성으로 들어와 조용히 바뀌는 경우를 잡는다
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
        // MAXVALUE(V2 마이그레이션)와 MAX_SEQUENCE 는 따로 적혀 있어 한쪽만 바꾸는 실수를 잡는다
        Object maxValue = entityManager
                .createNativeQuery("SELECT max_value FROM pg_sequences WHERE sequencename = 'account_number_seq'")
                .getSingleResult();

        assertThat(((Number) maxValue).longValue()).isEqualTo(AccountNumber.MAX_SEQUENCE);
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void 트랜잭션_밖에서도_시퀀스_번호를_받을_수_있다() {
        // 리포지토리 기본 트랜잭션은 읽기 전용인데 nextval 은 쓰기라 PostgreSQL 이 거부할 수 있다
        assertThat(accountRepository.nextAccountSequence()).isPositive();
    }

    @Test
    void 저장한_계좌를_다시_읽으면_개설_시각까지_그대로다() {
        // Instant.now() 는 실제로 나노초까지 준다
        Instant openedAt = Instant.parse("2026-11-17T01:02:03.123456789Z");
        AccountEntity account = AccountEntity.open("T-0000000001", "홍길동", openedAt);
        accountRepository.save(account);

        // clear 를 안 하면 아래 조회가 DB 가 아니라 1차 캐시의 같은 객체를 돌려줘서, 저장된 값을 확인할 수 없다
        entityManager.flush();
        entityManager.clear();

        AccountEntity found =
                accountRepository.findByAccountNumber("T-0000000001").orElseThrow();

        // 다르면 개설 응답의 시각과 나중에 조회한 시각이 달라진다
        assertThat(found.getOpenedAt()).isEqualTo(account.getOpenedAt());
        assertThat(found.getOpenedAt()).isEqualTo(Instant.parse("2026-11-17T01:02:03.123456Z"));
        assertThat(found.getBalance()).isEqualByComparingTo("0");
    }
}
