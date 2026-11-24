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

// 계좌 개설 서비스를 실제 PostgreSQL 에 붙여 검증한다: 번호 발급 → 엔티티 생성 → 저장
// @DataJpaTest 는 JPA 관련 빈만 띄우므로, 서비스(AccountService)와 고정 시각 Clock 은 @Import 로 직접 넣는다
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE) // H2 로 바꿔치기하지 말 것
// TestcontainersConfiguration: 실제 PostgreSQL 연결. 빼면 DB 가 없어 테스트가 시작되지 않는다
// AccountService: 테스트 대상. @DataJpaTest 는 @Service 를 스캔하지 않아서 직접 넣어야 한다
// FixedClockConfig: 고정 시각 Clock. 운영용 ClockConfig 는 이 슬라이스에서 스캔되지 않으므로 Clock 빈은 이것 하나다
@Import({TestcontainersConfiguration.class, AccountService.class, AccountServiceTest.FixedClockConfig.class})
class AccountServiceTest {

    // 테스트에서 쓸 "멈춘 시계". 언제 실행해도 항상 이 시각을 돌려준다
    static final Instant FIXED_NOW = Instant.parse("2026-11-17T09:00:00Z");

    @TestConfiguration // 테스트에서만 쓰는 빈 설정
    static class FixedClockConfig {
        @Bean // 운영 ClockConfig 와 같은 이름(clock)의 빈. 서비스가 주입받는 Clock 이 바로 이것이 된다
        Clock clock() {
            return Clock.fixed(FIXED_NOW, ZoneOffset.UTC); // 실제 시각 대신 고정 시각을 주입한다
        }
    }

    // 테스트 클래스는 생성자 주입 대신 필드 주입을 쓰는 관례 (운영 코드는 생성자 주입)
    @Autowired
    AccountService accountService;

    @Autowired
    AccountRepository accountRepository;

    @Autowired
    EntityManager entityManager; // 1차 캐시를 비워 DB 에서 다시 읽게 할 때 쓴다

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED) // 테스트가 여는 큰 트랜잭션을 끈다: 운영처럼 서비스가 스스로 트랜잭션을 열고 커밋한다
    void 트랜잭션_밖에서_개설하면_DB에_커밋되어_다른_조회에서도_보인다() {
        // 다른 테스트들은 @DataJpaTest 가 감싼 트랜잭션 안에서 돌아서, 서비스의 트랜잭션 설정이 틀려도(예: readOnly) 통과한다
        // 이 테스트는 그 감싸기를 끄고 서비스를 부른다 → 서비스 트랜잭션이 읽기 전용이 아니라 쓰기·커밋이 되는지 확인한다
        //   (확인: 서비스를 readOnly = true 로 바꾸면 "cannot execute nextval() in a read-only transaction" 으로 실패한다)
        // 한계: @Transactional 을 아예 지우면 이 테스트도 통과한다(직접 실행해 확인). save() 가 자기 트랜잭션으로 커밋하기 때문이다
        //   여러 저장을 한 트랜잭션으로 묶어야 하는 단계(입금 + 원장)에서 "중간 실패 시 전부 롤백" 테스트로 따로 잡는다
        String accountNumber = accountService.open("박영희").accountNumber();
        try {
            // 서비스와 다른 트랜잭션(다른 DB 세션)에서 조회한다. 커밋이 안 됐으면 여기서 찾지 못한다
            assertThat(accountRepository.findByAccountNumber(accountNumber)).isPresent();
        } finally {
            // 진짜로 커밋된 데이터라 롤백되지 않는다. 지우지 않으면 같은 컨테이너를 쓰는 다른 테스트에 남는다
            accountRepository.findByAccountNumber(accountNumber).ifPresent(accountRepository::delete);
        }
    }

    @Test
    void 계좌를_개설하면_발급한_계좌번호로_저장된다() {
        AccountResult opened = accountService.open(" 홍길동 "); // 엔티티가 아니라 결과 객체를 받는다 (앞뒤 공백은 개설 때 제거된다)

        entityManager.flush(); // INSERT 를 DB 로 보낸다
        entityManager.clear(); // 1차 캐시를 비운다. 안 비우면 아래 조회가 DB 가 아니라 메모리 객체를 돌려준다

        // 발급 형식(100- + 10자리)을 따르는지
        assertThat(opened.accountNumber()).matches("100-\\d{10}");
        // 결과 객체의 나머지 필드도 엔티티에서 제대로 옮겨졌는지 (toResult 에서 필드를 잘못 옮기면 여기서 실패)
        assertThat(opened.ownerName()).isEqualTo("홍길동"); // 공백 제거까지 결과에 전달된다
        assertThat(opened.balance()).isEqualByComparingTo("0");
        assertThat(opened.status()).isEqualTo(AccountStatus.ACTIVE);
        // DB 에서 그 번호로 다시 찾을 수 있는지 (저장이 실제로 됐는지)
        AccountEntity found =
                accountRepository.findByAccountNumber(opened.accountNumber()).orElseThrow();
        assertThat(found.getOwnerName()).isEqualTo("홍길동");
        assertThat(found.getBalance()).isEqualByComparingTo("0"); // 개설 시 잔액 0
    }

    @Test
    void 개설_시각은_주입받은_Clock의_시각이다() {
        AccountResult opened = accountService.open("홍길동");

        // 서비스가 Instant.now() 를 직접 부르면 실제 현재 시각이 들어가서 이 단언이 실패한다
        // Clock 을 주입받아 쓰면 테스트가 정한 시각이 들어가므로, 시각에 따라 달라지는 로직도 검증할 수 있다
        assertThat(opened.openedAt()).isEqualTo(FIXED_NOW);
    }

    @Test
    void 두_번_개설하면_서로_다른_계좌번호가_발급된다() {
        // 같은 사람이 두 번 개설해도 계좌번호는 달라야 한다. 같으면 DB UNIQUE 제약에서 두 번째 저장이 실패한다
        String first = accountService.open("김철수").accountNumber();
        String second = accountService.open("김철수").accountNumber();

        assertThat(first).isNotEqualTo(second);
    }

    @Test
    void 예금주_이름이_비어_있으면_개설되지_않는다() {
        // 엔티티 규칙(빈 이름 거부)이 서비스를 거쳐도 그대로 지켜지는지
        assertThatThrownBy(() -> accountService.open("  ")).isInstanceOf(IllegalArgumentException.class);
    }
}
