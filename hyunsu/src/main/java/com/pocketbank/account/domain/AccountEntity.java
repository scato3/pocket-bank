package com.pocketbank.account.domain;

import com.pocketbank.account.AccountStatus;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

// setter 는 두지 않는다. 계좌는 open() 으로만 만들고, 잔액은 이름 있는 도메인 메서드로만 바꾼다(입금은 레슨 3부터)
@Entity
@Table(name = "accounts")
class AccountEntity {

    static final int ACCOUNT_NUMBER_MAX_LENGTH = 20; // V1 의 VARCHAR(20) 과 같아야 한다
    static final int OWNER_NAME_MAX_LENGTH = 50; // V1 의 VARCHAR(50) 과 같아야 한다

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    // updatable = false: 개설 후 바뀌면 안 되는 값이다. 실수로 값을 바꿔도 오류 없이 UPDATE 에서 빠진다(거부가 아니라 무시)
    @Column(name = "account_number", nullable = false, updatable = false, length = ACCOUNT_NUMBER_MAX_LENGTH)
    private String accountNumber;

    @Column(name = "owner_name", nullable = false, length = OWNER_NAME_MAX_LENGTH)
    private String ownerName;

    @Column(name = "balance", nullable = false, precision = 19, scale = 0)
    private BigDecimal balance;

    // 기본값 ORDINAL 은 enum 순서 번호를 저장해서, 순서가 바뀌면 기존 데이터의 의미가 바뀐다
    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 20)
    private AccountStatus status;

    @Column(name = "opened_at", nullable = false, updatable = false)
    private Instant openedAt;

    protected AccountEntity() {} // JPA 전용. 필수값 없는 계좌를 밖에서 만들지 못하게 protected

    static AccountEntity open(String accountNumber, String ownerName, Instant openedAt) {
        if (openedAt == null) {
            throw new IllegalArgumentException("openedAt must not be null");
        }
        AccountEntity account = new AccountEntity();
        account.accountNumber = requireText(accountNumber, "accountNumber", ACCOUNT_NUMBER_MAX_LENGTH);
        account.ownerName = requireText(ownerName, "ownerName", OWNER_NAME_MAX_LENGTH);
        account.balance = BigDecimal.ZERO;
        account.status = AccountStatus.ACTIVE;
        // TIMESTAMPTZ 는 마이크로초까지만 저장한다(그 아래는 반올림). 미리 잘라 두지 않으면
        // 저장 전 값(.123456789)과 다시 읽은 값(.123457)이 달라진다
        account.openedAt = openedAt.truncatedTo(ChronoUnit.MICROS);
        return account;
    }

    // 채널계 검증과 별개로 여기서도 지킨다. 공백만 있는 문자열은 DB 의 NOT NULL 로 못 막는다
    private static String requireText(String value, String name, int maxLength) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
        String trimmed = value.strip(); // trim() 과 달리 전각 공백 같은 유니코드 공백도 지운다
        // length() 는 이모지·확장 한자를 2로 센다. VARCHAR 와 같은 글자 수 기준으로 센다
        if (trimmed.codePointCount(0, trimmed.length()) > maxLength) {
            throw new IllegalArgumentException(name + " must be at most " + maxLength + " characters");
        }
        return trimmed;
    }

    String getAccountNumber() {
        return accountNumber;
    }

    String getOwnerName() {
        return ownerName;
    }

    BigDecimal getBalance() {
        return balance;
    }

    AccountStatus getStatus() {
        return status;
    }

    Instant getOpenedAt() {
        return openedAt;
    }
}
