package com.pocketbank.account.domain;

import com.pocketbank.account.InterbankTransferStatus;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;

interface InterbankTransferRepository extends JpaRepository<InterbankTransferEntity, Long> {

    Optional<InterbankTransferEntity> findByPublicId(UUID publicId);

    // 복구 작업용. 부분 인덱스(ix_interbank_transfers_open)를 쓴다
    List<InterbankTransferEntity> findTop100ByStatusInAndRequestedAtBeforeOrderByRequestedAt(
            Collection<InterbankTransferStatus> statuses, Instant requestedBefore);

    // 결과 반영은 송금 건 → 계좌 순서로 잠근다. 같은 송금에 결과가 동시에 와도 하나만 보류를 확정·해제한다
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<InterbankTransferEntity> findForUpdateByPublicId(UUID publicId);
}
