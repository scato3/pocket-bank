package com.pocketbank.account.domain;

import jakarta.persistence.LockModeType;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

interface AccountRepository extends JpaRepository<AccountEntity, Long> {

    Optional<AccountEntity> findByAccountNumber(String accountNumber);

    // PostgreSQL 에는 SELECT ... FOR NO KEY UPDATE 로 나간다(확인: Hibernate 7.4 테스트 SQL 로그). 같은 계좌를 잠그려는
    // 다른 트랜잭션은 이 트랜잭션이 끝날 때까지 기다렸다가 커밋된 잔액을 읽는다. 원장 INSERT 의 외래 키 검사는 막지 않는다
    // 잔액을 바꾸는 트랜잭션의 첫 조회로 쓴다. 먼저 락 없이 읽으면 영속성 컨텍스트가 그 오래된 엔티티를 돌려준다
    // (재현: 레슨 8 ⑤에서 이체 전에 계좌를 락 없이 읽자 양방향 이체 테스트의 잔액이 10000 보다 적게 남았다)
    // find 와 By 사이의 ForUpdate 는 이름일 뿐 조건이 아니다. 잠그는 건 @Lock 이다
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<AccountEntity> findForUpdateByAccountNumber(String accountNumber);

    // 계좌번호만 읽는다. 엔티티로 읽으면 잠그기 전 값이 영속성 컨텍스트에 남아 뒤의 잠금 조회가 그 오래된 엔티티를 돌려준다
    // (위 findForUpdateByAccountNumber 의 함정). 취소가 원장 줄의 계좌 id 로 잠글 순서(계좌번호)를 정할 때 쓴다
    // 함정: @Query 없이 이름만 두면 find 와 By 사이(AccountNumber)는 무시되고 엔티티 전체를 읽는다(확인: ClassCastException)
    @Query("SELECT a.accountNumber FROM AccountEntity a WHERE a.id = :id")
    Optional<String> findAccountNumberById(long id);

    // nextval 은 PostgreSQL 함수라 JPQL 로 쓸 수 없어 native 쿼리로 실행한다
    @Query(value = "SELECT nextval('account_number_seq')", nativeQuery = true)
    long nextAccountSequence();
}
