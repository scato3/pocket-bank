package com.pocketbank.account.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.pocketbank.TestcontainersConfiguration;
import com.pocketbank.account.AccountResult;
import com.pocketbank.account.AccountStatus;
import jakarta.persistence.EntityManager;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
// @DataJpaTest 는 @Service 와 운영 ClockConfig 를 스캔하지 않아 직접 넣는다. Clock 빈은 FixedClockConfig 하나다
@Import({TestcontainersConfiguration.class, AccountService.class, AccountServiceTest.FixedClockConfig.class})
class AccountServiceTest {

    static final Instant FIXED_NOW = Instant.parse("2026-11-17T09:00:00Z");

    @TestConfiguration
    static class FixedClockConfig {
        @Bean
        Clock clock() {
            return Clock.fixed(FIXED_NOW, ZoneOffset.UTC);
        }
    }

    @Autowired
    AccountService accountService;

    @Autowired
    AccountRepository accountRepository;

    @Autowired
    EntityManager entityManager;

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void 트랜잭션_밖에서_개설하면_DB에_커밋되어_다른_조회에서도_보인다() {
        // 다른 테스트는 @DataJpaTest 트랜잭션 안이라 서비스가 readOnly 여도 통과한다. 이 테스트만 실패한다
        //   (확인: readOnly = true 로 바꾸면 "cannot execute nextval() in a read-only transaction")
        // 한계: @Transactional 을 지워도 통과한다(확인함). save() 가 자기 트랜잭션으로 커밋해서다
        //   입금 + 원장 단계의 "중간 실패 시 전부 롤백" 테스트로 따로 잡는다
        String accountNumber = accountService.open("박영희").accountNumber();
        try {
            assertThat(accountRepository.findByAccountNumber(accountNumber)).isPresent();
        } finally {
            // 커밋된 데이터라 직접 지운다
            accountRepository.findByAccountNumber(accountNumber).ifPresent(accountRepository::delete);
        }
    }

    @Test
    void 계좌를_개설하면_발급한_계좌번호로_저장된다() {
        AccountResult opened = accountService.open(" 홍길동 ");

        entityManager.flush();
        entityManager.clear();

        assertThat(opened.accountNumber()).matches("100-\\d{10}");
        // toResult 에서 필드를 잘못 옮기면 여기서 실패
        assertThat(opened.ownerName()).isEqualTo("홍길동");
        assertThat(opened.balance()).isEqualByComparingTo("0");
        assertThat(opened.status()).isEqualTo(AccountStatus.ACTIVE);
        AccountEntity found =
                accountRepository.findByAccountNumber(opened.accountNumber()).orElseThrow();
        assertThat(found.getOwnerName()).isEqualTo("홍길동");
        assertThat(found.getBalance()).isEqualByComparingTo("0");
    }

    @Test
    void 개설_시각은_주입받은_Clock의_시각이다() {
        AccountResult opened = accountService.open("홍길동");

        // 서비스가 Instant.now() 를 직접 부르면 실패한다
        assertThat(opened.openedAt()).isEqualTo(FIXED_NOW);
    }

    @Test
    void 두_번_개설하면_서로_다른_계좌번호가_발급된다() {
        String first = accountService.open("김철수").accountNumber();
        String second = accountService.open("김철수").accountNumber();

        assertThat(first).isNotEqualTo(second);
    }

    @Test
    void 예금주_이름이_비어_있으면_개설되지_않는다() {
        assertThatThrownBy(() -> accountService.open("  ")).isInstanceOf(IllegalArgumentException.class);
    }
}
