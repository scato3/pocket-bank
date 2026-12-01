package com.pocketbank.account.domain;

import jakarta.persistence.LockModeType;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.repository.Repository;

// JpaRepository 대신 Repository 를 상속해 필요한 메서드만 연다. JpaRepository 는 delete·deleteAll 을 함께 열어
// 추가만 하는 원장을 지울 길이 생긴다
interface JournalEntryRepository extends Repository<JournalEntryEntity, Long> {

    JournalEntryEntity save(JournalEntryEntity entry);

    Optional<JournalEntryEntity> findById(Long id);

    // 취소할 원전표를 고객이 가진 거래번호(public_id)로 찾아 잠근다. 같은 거래를 동시에 취소하면 뒤 요청이 여기서 기다렸다가
    // 커밋된 상태(REVERSED)를 읽는다
    // 앱 계정은 전표의 status 만 UPDATE 할 수 있는데, 잠금은 이 컬럼 UPDATE 권한으로 된다(확인: AppDbRolePrivilegeTest)
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<JournalEntryEntity> findForUpdateByPublicId(UUID publicId);
}
