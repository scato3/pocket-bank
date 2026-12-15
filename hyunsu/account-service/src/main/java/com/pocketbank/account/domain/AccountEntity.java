package com.pocketbank.account.domain;

import com.pocketbank.account.AccountStatus;
import com.pocketbank.shared.BusinessException;
import com.pocketbank.shared.ErrorCode;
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
import java.util.Objects;
import java.util.UUID;

// 계좌 엔티티. setter 없이 open() 으로만 만들고 잔액·상태는 도메인 메서드로만 바꾼다
@Entity
@Table(name = "accounts")
class AccountEntity {

    static final int ACCOUNT_NUMBER_MAX_LENGTH = 20; // V1 의 VARCHAR(20) 과 같아야 한다
    static final int OWNER_NAME_MAX_LENGTH = 50; // V1 의 VARCHAR(50) 과 같아야 한다
    static final BigDecimal MAX_BALANCE = new BigDecimal("9999999999999999999"); // V1 의 NUMERIC(19, 0) 최댓값

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    // updatable = false 는 거부가 아니라 무시다. 값을 바꿔도 오류 없이 UPDATE 에서 빠진다
    @Column(name = "account_number", nullable = false, updatable = false, length = ACCOUNT_NUMBER_MAX_LENGTH)
    private String accountNumber;

    @Column(name = "owner_id", nullable = false, updatable = false)
    private UUID ownerId;

    @Column(name = "owner_name", nullable = false, length = OWNER_NAME_MAX_LENGTH)
    private String ownerName;

    @Column(name = "balance", nullable = false, precision = 19, scale = 0)
    private BigDecimal balance;

    // 결과를 기다리는 타행 송금이 묶어 둔 금액. 나가는 돈은 balance 가 아니라 지급 가능 잔액(balance - heldAmount)으로 본다
    @Column(name = "held_amount", nullable = false, precision = 19, scale = 0)
    private BigDecimal heldAmount;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 20)
    private AccountStatus status;

    @Column(name = "opened_at", nullable = false, updatable = false)
    private Instant openedAt;

    protected AccountEntity() {}

    static AccountEntity open(String accountNumber, UUID ownerId, String ownerName, Instant openedAt) {
        AccountEntity account = new AccountEntity();
        account.accountNumber = accountNumber;
        account.ownerId = Objects.requireNonNull(ownerId);
        account.ownerName = normalizeOwnerName(ownerName);
        account.balance = BigDecimal.ZERO;
        account.heldAmount = BigDecimal.ZERO;
        account.status = AccountStatus.ACTIVE;
        // TIMESTAMPTZ 는 마이크로초까지만 저장한다(그 아래는 반올림). 미리 자르지 않으면 저장 전 값과 다시 읽은 값이 다르다
        account.openedAt = openedAt.truncatedTo(ChronoUnit.MICROS);
        return account;
    }

    // 예금주 이름 규칙은 여기 한 곳에 둔다(채널계는 누락만 본다). 거부는 업무 오류(400)다
    private static String normalizeOwnerName(String ownerName) {
        if (ownerName == null) {
            throw new BusinessException(ErrorCode.INVALID_OWNER_NAME);
        }
        // 앞뒤 공백·줄바꿈·탭은 지우고, 가운데 남은 숨은 문자는 거부한다
        String trimmed = stripUnicodeSpaces(ownerName);
        if (trimmed.isEmpty()) {
            throw new BusinessException(ErrorCode.INVALID_OWNER_NAME);
        }
        // 제어 문자(NUL 등)는 PostgreSQL 이 거부해 500 이 된다. 서식 문자(방향 바꾸기·폭 0 공백)는 받는 사람 이름 위조에 쓰이고,
        // 짝 없는 서로게이트는 깨진 글자로 저장된다. ZWNJ 가 든 이름, ZWJ 로 이은 이모지 시퀀스도 함께 거부된다
        if (trimmed.codePoints().anyMatch(AccountEntity::isForbiddenChar)) {
            throw new BusinessException(ErrorCode.INVALID_OWNER_NAME);
        }
        // length() 는 이모지·확장 한자를 2로 센다. VARCHAR 와 같은 글자 수 기준으로 센다
        if (trimmed.codePointCount(0, trimmed.length()) > OWNER_NAME_MAX_LENGTH) {
            throw new BusinessException(ErrorCode.INVALID_OWNER_NAME);
        }
        return trimmed;
    }

    private static boolean isForbiddenChar(int codePoint) {
        int type = Character.getType(codePoint);
        return type == Character.CONTROL || type == Character.FORMAT || type == Character.SURROGATE;
    }

    // strip() 은 NBSP(U+00A0) 같은 유니코드 공백을 못 지워 isSpaceChar 까지 본다
    // 서로게이트 반쪽은 공백으로 판정되지 않아 char 단위로 잘라도 글자가 깨지지 않는다
    private static String stripUnicodeSpaces(String value) {
        int start = 0;
        int end = value.length();
        while (start < end && isSpace(value.charAt(start))) {
            start++;
        }
        while (end > start && isSpace(value.charAt(end - 1))) {
            end--;
        }
        return value.substring(start, end);
    }

    private static boolean isSpace(char c) {
        return Character.isWhitespace(c) || Character.isSpaceChar(c);
    }

    BigDecimal deposit(BigDecimal amount) {
        if (!canReceive()) {
            throw new BusinessException(ErrorCode.ACCOUNT_CLOSED);
        }
        BigDecimal won = requireWholeWon(amount);
        BigDecimal newBalance = balance.add(won);
        if (newBalance.compareTo(MAX_BALANCE) > 0) {
            throw new BusinessException(ErrorCode.BALANCE_LIMIT_EXCEEDED);
        }
        this.balance = newBalance;
        return won;
    }

    // 잔액 확인과 차감은 같은 락 안에 있어야 한다. 호출하는 쪽이 계좌를 잠그고 읽는다
    BigDecimal withdraw(BigDecimal amount) {
        requireCanSend();
        BigDecimal won = requireAvailable(amount);
        this.balance = balance.subtract(won);
        return won;
    }

    // 타행 송금 결과를 기다리는 동안 돈을 묶는다. 잔액과 원장은 결과가 확정될 때 바뀐다
    BigDecimal hold(BigDecimal amount) {
        requireCanSend();
        BigDecimal won = requireAvailable(amount);
        this.heldAmount = heldAmount.add(won);
        return won;
    }

    // 송금 성공: 묶은 돈이 실제로 나간다. 보류 중에 계좌가 정지돼도 확정한다(상대 은행은 이미 입금했다)
    void settleHold(BigDecimal amount) {
        this.heldAmount = heldAmount.subtract(amount);
        this.balance = balance.subtract(amount);
    }

    void releaseHold(BigDecimal amount) {
        this.heldAmount = heldAmount.subtract(amount);
    }

    private BigDecimal requireAvailable(BigDecimal amount) {
        BigDecimal won = requireWholeWon(amount);
        if (getAvailableBalance().compareTo(won) < 0) {
            throw new BusinessException(ErrorCode.INSUFFICIENT_BALANCE);
        }
        return won;
    }

    // 정지 계좌는 나가는 돈만 막고(입금·이체 받기 허용), 해지 계좌는 모두 막는다
    // 함정: enum switch 문은 case 를 빠뜨려도 컴파일된다. case null 이 있어야 전수 검사가 켜진다. default 를 두지 않는다
    void requireCanSend() {
        switch (status) {
            case ACTIVE -> {}
            case SUSPENDED -> throw new BusinessException(ErrorCode.ACCOUNT_SUSPENDED);
            case CLOSED -> throw new BusinessException(ErrorCode.ACCOUNT_CLOSED);
            case null -> throw new IllegalStateException("status is null");
        }
    }

    void requireCanReceiveTransfer() {
        if (!canReceive()) {
            throw new BusinessException(ErrorCode.TRANSFER_RECEIVER_CLOSED);
        }
    }

    private boolean canReceive() {
        return switch (status) {
            case ACTIVE, SUSPENDED -> true;
            case CLOSED -> false;
        };
    }

    // 정지 중 해지는 정지를 푼 뒤에만 한다. 정지 사유(사고 신고 등)를 해지로 우회하지 못하게 한다
    // 호출하는 쪽이 계좌를 잠그고 읽어야 한다(잔액 확인과 상태 변경을 같은 락 안에서)
    // 상태 변경 셋 모두 이미 그 상태면 그대로 둔다. 응답을 못 받고 다시 보낸 요청이 실패로 보이지 않게 한다
    void suspend() {
        if (status == AccountStatus.SUSPENDED) {
            return;
        }
        requireStatus(AccountStatus.ACTIVE);
        this.status = AccountStatus.SUSPENDED;
    }

    void reactivate() {
        if (status == AccountStatus.ACTIVE) {
            return;
        }
        requireStatus(AccountStatus.SUSPENDED);
        this.status = AccountStatus.ACTIVE;
    }

    // 상태를 먼저 본다. 정지 계좌에 "잔액이 남았다"고 안내하면 잔액을 비워도 해지되지 않는다
    void close() {
        if (status == AccountStatus.CLOSED) {
            return;
        }
        requireStatus(AccountStatus.ACTIVE);
        if (balance.signum() != 0) {
            throw new BusinessException(ErrorCode.ACCOUNT_BALANCE_REMAINING);
        }
        this.status = AccountStatus.CLOSED;
    }

    private void requireStatus(AccountStatus expected) {
        if (status != expected) {
            throw new BusinessException(ErrorCode.INVALID_STATUS_TRANSITION);
        }
    }

    // NUMERIC(19,0) 은 소수를 거부하지 않고 반올림해 저장한다(100.5 → 101). 그래서 저장 전에 여기서 거부한다
    // 원장에도 이 반환값을 적어 잔액과 원장이 같은 금액을 쓴다
    private static BigDecimal requireWholeWon(BigDecimal amount) {
        if (amount == null || amount.signum() <= 0) {
            throw new BusinessException(ErrorCode.INVALID_AMOUNT);
        }
        // setScale 보다 먼저 본다. 1E+100000000 같은 값은 setScale 이 수십 초 걸리거나 예외가 난다. compareTo 는 바로 끝난다
        if (amount.compareTo(MAX_BALANCE) > 0) {
            throw new BusinessException(ErrorCode.INVALID_AMOUNT);
        }
        BigDecimal stripped = amount.stripTrailingZeros();
        if (stripped.scale() > 0) {
            throw new BusinessException(ErrorCode.INVALID_AMOUNT);
        }
        return stripped.setScale(0);
    }

    Long getId() {
        return id;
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

    BigDecimal getAvailableBalance() {
        return balance.subtract(heldAmount);
    }

    AccountStatus getStatus() {
        return status;
    }

    Instant getOpenedAt() {
        return openedAt;
    }
}
