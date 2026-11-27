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
import java.util.function.Function;

// setter 는 두지 않는다. 계좌는 open() 으로만 만들고, 잔액은 이름 있는 도메인 메서드(deposit 등)로만 바꾼다
@Entity
@Table(name = "accounts")
class AccountEntity {

    static final int ACCOUNT_NUMBER_MAX_LENGTH = 20; // V1 의 VARCHAR(20) 과 같아야 한다
    static final int OWNER_NAME_MAX_LENGTH = 50; // V1 의 VARCHAR(50) 과 같아야 한다
    static final BigDecimal MAX_BALANCE = new BigDecimal("9999999999999999999"); // V1 의 NUMERIC(19, 0) 최댓값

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
        // 계좌번호는 서버가 만든 값이라 틀리면 버그(500)이고, 이름은 고객 입력이라 업무 오류(400)다
        account.accountNumber = requireText(
                accountNumber,
                ACCOUNT_NUMBER_MAX_LENGTH,
                reason -> new IllegalArgumentException("accountNumber " + reason));
        account.ownerName = requireText(
                ownerName, OWNER_NAME_MAX_LENGTH, reason -> new BusinessException(ErrorCode.INVALID_OWNER_NAME));
        account.balance = BigDecimal.ZERO;
        account.status = AccountStatus.ACTIVE;
        // TIMESTAMPTZ 는 마이크로초까지만 저장한다(그 아래는 반올림). 미리 잘라 두지 않으면
        // 저장 전 값(.123456789)과 다시 읽은 값(.123457)이 달라진다
        account.openedAt = openedAt.truncatedTo(ChronoUnit.MICROS);
        return account;
    }

    // 채널계 검증과 별개로 여기서도 지킨다. 공백만 있는 문자열은 DB 의 NOT NULL 로 못 막는다
    private static String requireText(String value, int maxLength, Function<String, RuntimeException> rejected) {
        if (value == null) {
            throw rejected.apply("must not be blank");
        }
        // 앞뒤 공백·줄바꿈·탭은 지운다(복사·붙여넣기로 흔히 붙는다). 그 뒤 가운데 남은 숨은 문자는 거부한다
        String trimmed = stripUnicodeSpaces(value);
        if (trimmed.isEmpty()) {
            throw rejected.apply("must not be blank");
        }
        // 제어 문자(NUL 등)는 PostgreSQL 이 저장을 거부해 500 이 되고, 서식 문자(폭 없는 공백, ZWJ 등)·
        // 줄·문단 구분자·짝 없는 서로게이트는 보이지 않거나 깨진 글자로 저장된다
        // 서식 문자를 모두 거부하므로 ZWNJ 가 들어간 페르시아어 이름, 가족 이모지 시퀀스도 거부된다(의도한 결정)
        if (trimmed.codePoints().anyMatch(AccountEntity::isForbiddenChar)) {
            throw rejected.apply("must not contain control or invisible characters");
        }
        // length() 는 이모지·확장 한자를 2로 센다. VARCHAR 와 같은 글자 수 기준으로 센다
        if (trimmed.codePointCount(0, trimmed.length()) > maxLength) {
            throw rejected.apply("must be at most " + maxLength + " characters");
        }
        return trimmed;
    }

    private static boolean isForbiddenChar(int codePoint) {
        int type = Character.getType(codePoint);
        return type == Character.CONTROL
                || type == Character.FORMAT
                || type == Character.SURROGATE
                || type == Character.LINE_SEPARATOR
                || type == Character.PARAGRAPH_SEPARATOR;
    }

    // strip() 은 NBSP(U+00A0) 같은 유니코드 공백을 지우지 못해서 isSpaceChar 까지 공백으로 본다
    // 서로게이트 쌍의 반쪽은 공백으로 판정되지 않아 char 단위로 잘라도 글자가 깨지지 않는다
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

    // 금액 형식을 잔액보다 먼저 본다. 잔액 0 인 계좌에 100.5 를 출금하면 "잔액 부족"이 아니라 "금액 오류"로 안내한다
    // 잔액 확인과 차감은 같은 락 안에 있어야 한다. 호출하는 쪽이 계좌를 잠그고 읽는다(AccountRepository.findForUpdateByAccountNumber)
    BigDecimal withdraw(BigDecimal amount) {
        requireCanSend();
        BigDecimal won = requireWholeWon(amount);
        if (balance.compareTo(won) < 0) {
            throw new BusinessException(ErrorCode.INSUFFICIENT_BALANCE);
        }
        this.balance = balance.subtract(won);
        return won;
    }

    // 상태에 따른 거래 차단. 사용자 결정: 정지 계좌는 나가는 돈만 막고(입금·이체 받기 허용), 해지 계좌는 모두 막는다
    // 금액보다 먼저 본다. 금액을 고쳐 다시 보내도 어차피 거부된다
    // 안 막으면 정지 계좌에서 돈이 나가고, 해지 계좌 입금은 V9 제약에만 걸려 500 이 된다(재현 기록: 08-account-status-2.md)
    // default 를 두지 않는다. 상태가 늘면 빠뜨린 곳이 컴파일 오류로 드러난다
    // 함정: enum 의 switch 문은 빠뜨려도 컴파일된다. case null 이 있어야 모든 상태를 다뤘는지 검사한다(javac 25 로 확인).
    // status 는 NOT NULL 이라 case null 은 실제로 오지 않는다. 지우면 검사가 사라진다
    void requireCanSend() {
        switch (status) {
            case ACTIVE -> {}
            case SUSPENDED -> throw new BusinessException(ErrorCode.ACCOUNT_SUSPENDED);
            case CLOSED -> throw new BusinessException(ErrorCode.ACCOUNT_CLOSED);
            case null -> throw new IllegalStateException("status is null");
        }
    }

    // 이체 받는 계좌. 입금과 같은 규칙이지만 코드가 다르다(ErrorCode.TRANSFER_RECEIVER_CLOSED)
    void requireCanReceiveTransfer() {
        if (!canReceive()) {
            throw new BusinessException(ErrorCode.TRANSFER_RECEIVER_CLOSED);
        }
    }

    // switch 식은 case null 없이도 모든 상태를 다뤄야 컴파일된다
    private boolean canReceive() {
        return switch (status) {
            case ACTIVE, SUSPENDED -> true;
            case CLOSED -> false;
        };
    }

    // 허용하는 전이: ACTIVE → SUSPENDED, SUSPENDED → ACTIVE, ACTIVE → CLOSED(잔액 0원). CLOSED 는 되돌리지 않는다. 같은 상태로 바꾸기도 거부한다
    // 정지 중 해지는 정지를 푼 뒤에만 한다. 정지 사유(사고 신고 등)를 확인하지 않고 해지로 정지를 우회하지 못하게
    // 호출하는 쪽이 계좌를 잠그고 읽어야 한다(잔액 확인과 상태 변경을 같은 락 안에서). 해지·입금 동시 요청 재현은 레슨 8 ③
    void suspend() {
        requireStatus(AccountStatus.ACTIVE);
        this.status = AccountStatus.SUSPENDED;
    }

    void reactivate() {
        requireStatus(AccountStatus.SUSPENDED);
        this.status = AccountStatus.ACTIVE;
    }

    // 상태를 먼저 본다. 정지 계좌에 "잔액이 남았다"고 안내하면 잔액을 비워도 해지되지 않는다
    void close() {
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
    // 100.0, 1E+3 처럼 소수부가 0인 표현은 정수로 보고 scale 0 으로 맞춘다
    // deposit·withdraw 는 이 값을 돌려준다. 원장에는 이 값을 적어 잔액과 원장이 같은 금액을 쓰게 한다
    private static BigDecimal requireWholeWon(BigDecimal amount) {
        if (amount == null || amount.signum() <= 0) {
            throw new BusinessException(ErrorCode.INVALID_AMOUNT);
        }
        // setScale 보다 먼저 본다. 지수가 큰 값은 setScale 이 10 의 거듭제곱을 실제로 계산한다
        // (확인: 1E+2147483647 은 ArithmeticException, 1E+100000000 은 약 33초). compareTo 는 바로 끝난다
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

    AccountStatus getStatus() {
        return status;
    }

    Instant getOpenedAt() {
        return openedAt;
    }
}
