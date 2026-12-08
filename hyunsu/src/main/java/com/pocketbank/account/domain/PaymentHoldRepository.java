package com.pocketbank.account.domain;

import jakarta.persistence.LockModeType;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;

interface PaymentHoldRepository extends JpaRepository<PaymentHoldEntity, Long> {

    Optional<PaymentHoldEntity> findByHoldId(UUID holdId);

    // 확정·해제는 보류 → 계좌 순서로 잠근다. 확정과 해제가 동시에 와도 하나만 반영된다
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<PaymentHoldEntity> findForUpdateByHoldId(UUID holdId);
}
