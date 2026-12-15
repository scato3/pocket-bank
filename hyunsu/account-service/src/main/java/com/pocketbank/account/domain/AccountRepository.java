package com.pocketbank.account.domain;

import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

interface AccountRepository extends JpaRepository<AccountEntity, Long> {

    Optional<AccountEntity> findByAccountNumber(String accountNumber);

    boolean existsByAccountNumberAndOwnerId(String accountNumber, UUID ownerId);

    List<AccountEntity> findByOwnerIdOrderById(UUID ownerId);

    // SELECT ... FOR NO KEY UPDATE 로 나간다. 원장 INSERT 의 외래 키 검사는 막지 않는다
    // 함정: 잔액을 바꾸는 트랜잭션의 첫 조회여야 한다. 먼저 락 없이 읽으면 영속성 컨텍스트가 그 오래된 엔티티를 돌려준다
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<AccountEntity> findForUpdateByAccountNumber(String accountNumber);

    // 타행 송금 결과를 반영할 때 송금 건의 계좌 id 로 잠근다
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<AccountEntity> findForUpdateById(long id);

    // 계좌번호만 읽는다. 엔티티로 읽으면 위 잠금 조회가 그 오래된 엔티티를 돌려준다
    // 함정: @Query 없이 이름만 두면 find 와 By 사이(AccountNumber)는 무시되고 엔티티 전체를 읽는다
    @Query("SELECT a.accountNumber FROM AccountEntity a WHERE a.id = :id")
    Optional<String> findAccountNumberById(long id);

    @Query(value = "SELECT nextval('account_number_seq')", nativeQuery = true)
    long nextAccountSequence();
}
