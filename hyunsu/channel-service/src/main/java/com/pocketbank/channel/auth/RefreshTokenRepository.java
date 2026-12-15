package com.pocketbank.channel.auth;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

interface RefreshTokenRepository extends JpaRepository<RefreshTokenEntity, Long> {

    // 같은 토큰으로 동시에 온 재발급을 줄 세운다. 둘 다 "아직 안 씀"으로 읽으면 새 토큰이 두 벌 나간다
    @Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    Optional<RefreshTokenEntity> findForUpdateByTokenHash(String tokenHash);

    @Modifying
    @Query("UPDATE RefreshTokenEntity t SET t.revokedAt = :now WHERE t.userId = :userId AND t.revokedAt IS NULL")
    int revokeAll(@Param("userId") UUID userId, @Param("now") Instant now);
}
