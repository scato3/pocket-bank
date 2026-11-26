package com.pocketbank.account.domain;

import com.pocketbank.account.AccountResult;
import com.pocketbank.shared.BusinessException;
import com.pocketbank.shared.ErrorCode;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

// 계정계 루트의 정문(AccountApi)이 부르려고 public 으로 둔다
@Service
public class AccountService {

    private final AccountRepository accountRepository;
    private final JournalEntryRepository journalEntryRepository;
    private final Clock clock;

    public AccountService(
            AccountRepository accountRepository, JournalEntryRepository journalEntryRepository, Clock clock) {
        this.accountRepository = accountRepository;
        this.journalEntryRepository = journalEntryRepository;
        this.clock = clock;
    }

    // readOnly 로 두면 nextval·INSERT 가 "read-only transaction" 오류로 실패한다 (AccountServiceTest 가 확인)
    // 시퀀스 번호는 롤백돼도 되돌아가지 않아 계좌번호에 빈칸이 생길 수 있다. 정상이다
    @Transactional
    public AccountResult open(String ownerName) {
        long sequence = accountRepository.nextAccountSequence();
        String accountNumber = AccountNumber.format(sequence);
        Instant now = Instant.now(clock);
        AccountEntity account = AccountEntity.open(accountNumber, ownerName, now);
        AccountEntity saved = accountRepository.save(account);
        return toResult(saved);
    }

    // 잔액 변경과 원장 저장을 한 트랜잭션으로 묶는다. 원장 저장이 실패하면 잔액 변경도 롤백된다
    // 트랜잭션이 없으면 조회가 끝난 계좌는 영속성 컨텍스트에서 떨어져 잔액 변경이 저장되지 않고, 이를 save 로 메우면
    // 그 save 가 따로 커밋돼 원장 저장이 실패해도 잔액만 늘어난다 (AccountServiceTest 가 두 경우 모두 확인)
    // 락 없이 읽으므로 같은 계좌에 동시에 입금하면 한쪽 변경이 사라질 수 있다. 레슨 5 에서 막는다
    @Transactional
    public AccountResult deposit(String accountNumber, BigDecimal amount) {
        AccountEntity account = accountRepository
                .findByAccountNumber(accountNumber)
                .orElseThrow(() -> new BusinessException(ErrorCode.ACCOUNT_NOT_FOUND));
        BigDecimal won = account.deposit(amount);
        journalEntryRepository.save(JournalEntryEntity.deposit(account.getId(), won, Instant.now(clock)));
        return toResult(account);
    }

    // 트랜잭션이 필요한 이유와 락이 없는 문제(레슨 5)는 deposit 과 같다. 동시 출금은 AccountEntity.withdraw 참고
    @Transactional
    public AccountResult withdraw(String accountNumber, BigDecimal amount) {
        AccountEntity account = accountRepository
                .findByAccountNumber(accountNumber)
                .orElseThrow(() -> new BusinessException(ErrorCode.ACCOUNT_NOT_FOUND));
        BigDecimal won = account.withdraw(amount);
        journalEntryRepository.save(JournalEntryEntity.withdrawal(account.getId(), won, Instant.now(clock)));
        return toResult(account);
    }

    // 엔티티 getter 가 이 패키지 안에서만 보이므로 결과 객체로의 변환은 여기서 한다
    private static AccountResult toResult(AccountEntity account) {
        return new AccountResult(
                account.getAccountNumber(),
                account.getOwnerName(),
                account.getBalance(),
                account.getStatus(),
                account.getOpenedAt());
    }
}
