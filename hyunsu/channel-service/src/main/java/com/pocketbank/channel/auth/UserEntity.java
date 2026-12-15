package com.pocketbank.channel.auth;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "users")
class UserEntity {

    @Id
    @Column(name = "id", updatable = false)
    private UUID id;

    @Column(name = "login_id", nullable = false, updatable = false)
    private String loginId;

    @Column(name = "password_hash", nullable = false, updatable = false)
    private String passwordHash;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    protected UserEntity() {}

    static UserEntity create(String loginId, String passwordHash, Instant now) {
        UserEntity user = new UserEntity();
        user.id = UUID.randomUUID();
        user.loginId = loginId;
        user.passwordHash = passwordHash;
        user.createdAt = now;
        return user;
    }

    UUID id() {
        return id;
    }

    String passwordHash() {
        return passwordHash;
    }
}
