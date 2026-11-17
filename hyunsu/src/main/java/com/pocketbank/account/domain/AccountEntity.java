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

// 계좌 엔티티: accounts 테이블의 한 행을 나타내는 Java 객체
// public 이 아니다: 같은 domain 패키지(다음 단계의 리포지토리·서비스)만 만들고 바꿀 수 있다
@Entity // JPA 가 관리하는 객체. 필드가 테이블 컬럼과 연결된다
@Table(name = "accounts") // 테이블 이름을 명시. 생략하면 클래스 이름에서 추측하므로, 클래스 이름을 바꾸면 매핑이 깨진다
class AccountEntity {

    static final int ACCOUNT_NUMBER_MAX_LENGTH = 20; // DB 컬럼 account_number VARCHAR(20) 과 같은 값
    static final int OWNER_NAME_MAX_LENGTH = 50; // DB 컬럼 owner_name VARCHAR(50) 과 같은 값

    @Id // 기본 키
    @GeneratedValue(strategy = GenerationType.IDENTITY) // id 는 DB 가 INSERT 할 때 만든다 (IDENTITY 컬럼). 저장 전에는 null
    private Long id;

    // 고객에게 보이는 계좌번호
    // updatable = false: 개설 후 바뀌지 않는다. 실수로 값을 바꿔도 UPDATE 문에 포함되지 않는다
    @Column(name = "account_number", nullable = false, updatable = false, length = ACCOUNT_NUMBER_MAX_LENGTH)
    private String accountNumber;

    // 예금주 이름. 인증(22번) 전까지 계좌 주인을 나타내는 유일한 정보
    @Column(name = "owner_name", nullable = false, length = OWNER_NAME_MAX_LENGTH)
    private String ownerName;

    // 금액은 BigDecimal (DB NUMERIC 과 짝). double 로 두면 앱 시작 시 스키마 검증에서 막힌다 (float 를 기대함)
    @Column(name = "balance", nullable = false, precision = 19, scale = 0)
    private BigDecimal balance;

    // STRING: enum 이름("ACTIVE")을 저장. 생략하면 ORDINAL(순서 번호 0, 1, 2)이 되어 DB 의 VARCHAR 와 맞지 않고,
    // enum 순서를 바꾸는 순간 기존 데이터의 의미가 뒤바뀐다
    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 20)
    private AccountStatus status;

    // Instant: UTC 기준 시각 (DB TIMESTAMPTZ 와 짝). LocalDateTime 은 어느 시간대인지 알 수 없다
    // updatable = false: 개설 시각은 한 번 정하면 바뀌지 않는다
    @Column(name = "opened_at", nullable = false, updatable = false)
    private Instant openedAt;

    // JPA 전용 기본 생성자. DB 에서 읽은 행으로 객체를 만들 때 JPA 가 쓴다
    // protected: 다른 코드가 new AccountEntity() 로 계좌번호·이름 없는 계좌를 만들지 못하게 막는다
    protected AccountEntity() {}

    // 계좌 개설은 이 메서드로만 한다. 필수값 검증과 초기값(잔액 0, 상태 ACTIVE)을 한 곳에서 보장한다
    static AccountEntity open(String accountNumber, String ownerName, Instant openedAt) {
        if (openedAt == null) { // 개설 시각 없이 저장하면 NOT NULL 제약에서 DB 오류가 난다
            throw new IllegalArgumentException("openedAt must not be null");
        }
        AccountEntity account = new AccountEntity();
        account.accountNumber = requireText(accountNumber, "accountNumber", ACCOUNT_NUMBER_MAX_LENGTH);
        account.ownerName = requireText(ownerName, "ownerName", OWNER_NAME_MAX_LENGTH);
        account.balance = BigDecimal.ZERO; // 개설 시 잔액은 항상 0. 밖에서 정할 수 없다
        account.status = AccountStatus.ACTIVE; // 개설 직후 상태는 항상 정상
        // 시각은 밖에서 받는다 (Instant.now() 를 여기서 부르면 테스트에서 시각을 고정할 수 없다)
        // 마이크로초(6자리)로 자른다: DB TIMESTAMPTZ 는 마이크로초까지만 저장하고 그 아래는 반올림한다
        // 안 자르면 저장 전 객체(.123456789)와 DB 에서 다시 읽은 값(.123457)이 달라서, 개설 응답과 나중 조회 시각이 어긋난다
        account.openedAt = openedAt.truncatedTo(ChronoUnit.MICROS);
        return account;
    }

    // 문자열 필수값 규칙: 비어 있으면 거부, 앞뒤 공백 제거, 최대 길이 확인
    // HTTP 요청 검증(채널계)과 별개로 엔티티에서도 지킨다. 채널계를 거치지 않는 호출(배치·다른 모듈)이 생겨도
    // 잘못된 값이 DB 까지 가지 않게 한다 (공백만 있는 문자열은 NOT NULL 제약으로 못 막는다)
    private static String requireText(String value, String name, int maxLength) {
        if (value == null || value.isBlank()) { // null, "", "   " 모두 거부
            throw new IllegalArgumentException(name + " must not be blank");
        }
        String trimmed = value.strip(); // 앞뒤 공백 제거 (" 홍길동 " → "홍길동"). 길이는 제거한 뒤에 잰다
        // codePointCount: 글자 수를 PostgreSQL VARCHAR 와 같은 기준(문자 단위)으로 센다
        // String.length() 는 이모지·일부 한자를 2로 세어서, DB 에는 들어가는 이름을 거부할 수 있다
        if (trimmed.codePointCount(0, trimmed.length()) > maxLength) { // 안 막으면 INSERT 때 DB 길이 초과 오류(500)
            throw new IllegalArgumentException(name + " must be at most " + maxLength + " characters");
        }
        return trimmed;
    }

    // setter 는 만들지 않는다. 잔액을 바꾸는 메서드(deposit, withdraw)는 다음 레슨에서 이름 있는 메서드로 추가한다
    // getter 는 값을 읽기만 한다. public 이 아니라서 같은 패키지(다음 단계의 서비스)만 쓸 수 있다

    // 계좌번호. 서비스가 결과 객체(응답)를 만들 때 쓴다
    String getAccountNumber() {
        return accountNumber;
    }

    // 예금주 이름 (공백 제거된 값)
    String getOwnerName() {
        return ownerName;
    }

    // 현재 잔액. 비교할 때는 equals 가 아니라 compareTo 를 쓴다 (0 과 0.00 은 equals 로 다르다)
    BigDecimal getBalance() {
        return balance;
    }

    // 계좌 상태. 다음 레슨들에서 출금·입금 가능 여부를 판단할 때 쓴다
    AccountStatus getStatus() {
        return status;
    }

    // 개설 시각 (UTC)
    Instant getOpenedAt() {
        return openedAt;
    }
}
