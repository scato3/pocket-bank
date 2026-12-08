package com.pocketbank.account.domain;

import jakarta.persistence.LockModeType;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.repository.Repository;

// JpaRepository 는 delete 를 열어 원장을 지울 길이 생긴다. 그래서 Repository 를 상속해 필요한 메서드만 연다
interface JournalEntryRepository extends Repository<JournalEntryEntity, Long> {

    JournalEntryEntity save(JournalEntryEntity entry);

    Optional<JournalEntryEntity> findById(Long id);

    // 동시 취소는 뒤 요청이 여기서 기다렸다가 커밋된 상태(REVERSED)를 읽는다
    // 앱 계정은 status 컬럼 UPDATE 권한만 있어도 FOR UPDATE 잠금이 된다
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<JournalEntryEntity> findForUpdateByPublicId(UUID publicId);
}
