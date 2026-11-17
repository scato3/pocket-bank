package com.pocketbank.account.domain;

import static org.assertj.core.api.Assertions.assertThat;

import com.pocketbank.TestcontainersConfiguration;
import jakarta.persistence.EntityManager;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

// 리포지토리를 실제 PostgreSQL 에 붙여 검증한다
// @DataJpaTest: JPA 관련 설정(엔티티·리포지토리·Flyway)만 띄우는 슬라이스 테스트. 테스트마다 트랜잭션을 열고 끝나면 롤백한다
// 같은 패키지(domain)에 둔 이유: 리포지토리와 엔티티가 public 이 아니라서 다른 패키지에서는 쓸 수 없다
// 테스트 계좌번호를 "T-"로 시작하게 한 이유: 실제 발급 형식("100-…")과 구분해서, 테스트 데이터인 게 바로 보이게
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE) // H2 로 바꿔치기하지 말 것
@Import(TestcontainersConfiguration.class) // 실제 PostgreSQL 컨테이너
class AccountRepositoryTest {

    // 테스트 클래스는 JUnit 이 객체를 만들기 때문에 생성자 주입 대신 필드 주입(@Autowired 필드)을 쓰는 게 관례다
    // (운영 코드는 spring-constructor-injection 규칙대로 생성자 주입)
    @Autowired
    AccountRepository accountRepository;

    @Autowired
    EntityManager entityManager; // JPA 의 1차 캐시(영속성 컨텍스트)를 비우는 데 쓴다

    @Test
    void 시퀀스는_호출할_때마다_더_큰_번호를_준다() {
        long first = accountRepository.nextAccountSequence(); // 시퀀스에서 번호 하나 꺼냄
        long second = accountRepository.nextAccountSequence(); // 한 번 더 꺼냄

        // 같은 번호가 두 번 나오면 계좌번호가 겹친다. 시퀀스는 롤백돼도 되돌아가지 않아서 테스트 순서와 상관없이 증가만 한다
        assertThat(second).isGreaterThan(first);
    }

    @Test
    void 시퀀스_최댓값은_계좌번호_형식의_최댓값과_같다() {
        // DB 시퀀스의 MAXVALUE(V2 파일)와 자바 상수(AccountNumber.MAX_SEQUENCE)는 따로 적혀 있다
        // 한쪽만 바꾸면: 시퀀스가 형식보다 큰 번호를 주거나(형식 오류), 형식이 허용하는 번호를 시퀀스가 못 준다
        // pg_sequences: PostgreSQL 이 시퀀스 설정을 보여 주는 시스템 뷰
        Object maxValue = entityManager
                .createNativeQuery("SELECT max_value FROM pg_sequences WHERE sequencename = 'account_number_seq'")
                .getSingleResult();

        assertThat(((Number) maxValue).longValue()).isEqualTo(AccountNumber.MAX_SEQUENCE);
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED) // 테스트가 여는 트랜잭션을 끈다: 서비스 없이 리포지토리를 바로 부르는 상황을 흉내 낸다
    void 트랜잭션_밖에서도_시퀀스_번호를_받을_수_있다() {
        // 리포지토리 메서드는 기본으로 읽기 전용 트랜잭션에서 실행된다. nextval 은 시퀀스 값을 바꾸는 "쓰기"라서
        // 읽기 전용이면 PostgreSQL 이 거부할 수 있다. 다음 단계의 서비스가 어떤 트랜잭션에서 부르든 동작해야 한다
        assertThat(accountRepository.nextAccountSequence()).isPositive();
    }

    @Test
    void 저장한_계좌를_다시_읽으면_개설_시각까지_그대로다() {
        // 나노초(9자리)까지 있는 시각. Instant.now() 는 실제로 이런 값을 준다
        Instant openedAt = Instant.parse("2026-11-17T01:02:03.123456789Z");
        AccountEntity account = AccountEntity.open("T-0000000001", "홍길동", openedAt); // 저장할 객체를 변수로 잡아 둔다
        accountRepository.save(account); // INSERT 예약 (아직 DB 로 안 갔을 수 있다)

        // flush: 지금까지의 변경을 INSERT 로 DB 에 보낸다
        // clear: JPA 1차 캐시를 비운다. 안 비우면 다음 조회가 DB 가 아니라 메모리의 같은 객체를 돌려줘서, DB 에 실제로 저장된 값을 확인할 수 없다
        entityManager.flush();
        entityManager.clear();

        // DB 에서 다시 읽는다. 없으면 저장이 안 된 것이므로 예외로 테스트 실패
        AccountEntity found =
                accountRepository.findByAccountNumber("T-0000000001").orElseThrow();

        // 메모리의 계좌와 DB 에서 읽은 계좌가 같은 시각이어야 한다
        // 다르면: 개설 직후 응답에 보낸 시각과 나중에 조회한 시각이 달라진다
        assertThat(found.getOpenedAt()).isEqualTo(account.getOpenedAt());
        // 값도 직접 고정한다: 마이크로초까지 남기고 아래는 잘라 낸다(…456). 반올림(…457)이나 초 단위로 바뀌면 실패
        assertThat(found.getOpenedAt()).isEqualTo(Instant.parse("2026-11-17T01:02:03.123456Z"));
        assertThat(found.getBalance()).isEqualByComparingTo("0"); // 잔액도 그대로
    }
}
