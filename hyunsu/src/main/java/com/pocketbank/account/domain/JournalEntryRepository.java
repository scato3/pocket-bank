package com.pocketbank.account.domain;

import java.util.Optional;
import org.springframework.data.repository.Repository;

// JpaRepository 대신 Repository 를 상속해 필요한 메서드만 연다. JpaRepository 는 delete·deleteAll 을 함께 열어
// 추가만 하는 원장을 지울 길이 생긴다
interface JournalEntryRepository extends Repository<JournalEntryEntity, Long> {

    JournalEntryEntity save(JournalEntryEntity entry);

    Optional<JournalEntryEntity> findById(Long id);
}
