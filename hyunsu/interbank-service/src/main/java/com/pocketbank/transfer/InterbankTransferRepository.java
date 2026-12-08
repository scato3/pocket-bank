package com.pocketbank.transfer;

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

    Optional<InterbankTransferEntity> findByIdempotencyKey(String idempotencyKey);

    List<InterbankTransferEntity> findByPublicIdIn(Collection<UUID> publicIds);

    // 상태를 바꾸는 쪽(요청 스레드·복구 작업)이 이 행에서 줄을 선다
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<InterbankTransferEntity> findForUpdateByPublicId(UUID publicId);

    // 복구 작업용. 부분 인덱스(ix_interbank_transfers_open)를 쓴다
    List<InterbankTransferEntity> findTop100ByStatusInAndRequestedAtBeforeOrderByRequestedAt(
            Collection<InterbankTransferStatus> statuses, Instant requestedBefore);
}
