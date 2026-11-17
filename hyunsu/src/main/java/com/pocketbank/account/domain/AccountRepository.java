package com.pocketbank.account.domain;

import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

// 계좌 저장소. accounts 테이블에 저장·조회하는 통로
// public 이 아니다: 계정계 domain 패키지 밖에서는 리포지토리로 계좌를 직접 저장하거나 바꿀 수 없다
// JpaRepository<AccountEntity, Long>: AccountEntity 엔티티, id 타입 Long. save·findById 같은 기본 메서드를 스프링이 자동으로 구현한다
interface AccountRepository extends JpaRepository<AccountEntity, Long> {

    // 계좌번호로 계좌를 찾는다. 메서드 이름 규칙(findBy + 필드명)만으로 스프링이 SQL 을 만든다
    // Optional: 없을 수도 있다는 걸 반환 타입으로 드러낸다. null 을 돌려주면 호출하는 쪽에서 NPE 가 나기 쉽다
    Optional<AccountEntity> findByAccountNumber(String accountNumber);

    // V2 에서 만든 시퀀스의 다음 번호를 받는다
    // nativeQuery = true: JPQL 이 아니라 PostgreSQL SQL 그대로 실행한다 (nextval 은 PostgreSQL 함수라 JPQL 로 못 쓴다)
    @Query(value = "SELECT nextval('account_number_seq')", nativeQuery = true)
    long nextAccountSequence();
}
