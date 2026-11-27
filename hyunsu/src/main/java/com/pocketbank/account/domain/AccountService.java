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
    private final DailyTransferLimit dailyTransferLimit;
    private final Clock clock;

    public AccountService(
            AccountRepository accountRepository,
            JournalEntryRepository journalEntryRepository,
            DailyTransferLimit dailyTransferLimit,
            Clock clock) {
        this.accountRepository = accountRepository;
        this.journalEntryRepository = journalEntryRepository;
        this.dailyTransferLimit = dailyTransferLimit;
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
    // 잠그고 읽는다. 락 없이 읽으면 동시 입금이 같은 잔액에 더해 한쪽 변경이 사라진다(AccountConcurrencyTest)
    @Transactional
    public AccountResult deposit(String accountNumber, BigDecimal amount) {
        AccountEntity account = lockAccount(accountNumber);
        BigDecimal won = account.deposit(amount);
        journalEntryRepository.save(JournalEntryEntity.deposit(account.getId(), won, Instant.now(clock)));
        return toResult(account);
    }

    // 트랜잭션과 락이 필요한 이유는 deposit 과 같다
    @Transactional
    public AccountResult withdraw(String accountNumber, BigDecimal amount) {
        AccountEntity account = lockAccount(accountNumber);
        BigDecimal won = account.withdraw(amount);
        journalEntryRepository.save(JournalEntryEntity.withdrawal(account.getId(), won, Instant.now(clock)));
        return toResult(account);
    }

    // 두 계좌를 요청 방향이 아니라 계좌번호 순서로 잠근다. 요청 방향대로 잠그면 A→B 와 B→A 가 서로 상대가 쥔 락을
    // 기다려 데드락이 난다(재현 기록: docs/changes/06-transfer-2.md, 양방향 100건 중 82건 40P01)
    // 순서는 모든 거래가 같기만 하면 된다. 잠그기 전에는 id 를 모르니 유일한 계좌번호를 쓴다
    // 함정: 여러 계좌를 잠그는 곳은 모두 계좌번호 순서를 쓴다. id 순서는 계좌번호 순서와 다를 수 있어 섞으면 다시 데드락이 난다
    @Transactional
    public AccountResult transfer(String fromAccountNumber, String toAccountNumber, BigDecimal amount) {
        if (fromAccountNumber.equals(toAccountNumber)) {
            throw new BusinessException(ErrorCode.SAME_ACCOUNT_TRANSFER);
        }
        boolean senderFirst = fromAccountNumber.compareTo(toAccountNumber) < 0;
        AccountEntity first = lockAccount(senderFirst ? fromAccountNumber : toAccountNumber);
        AccountEntity second = lockAccount(senderFirst ? toAccountNumber : fromAccountNumber);
        AccountEntity sender = senderFirst ? first : second;
        AccountEntity receiver = senderFirst ? second : first;
        // 두 계좌의 상태를 금액·잔액보다 먼저 본다. withdraw 는 보내는 계좌 상태만 보고 잔액 부족을 먼저 알려, 받는 계좌가
        // 해지된 걸 고객이 금액을 고쳐 다시 보낸 뒤에야 알게 된다(AccountServiceTest)
        sender.requireCanSend();
        receiver.requireCanReceiveTransfer();
        BigDecimal won = sender.withdraw(amount);
        // 거래 시각은 한 번만 읽어 한도 검사와 전표에 같이 쓴다. 따로 읽으면 그 사이 한국 자정을 넘길 때 11-17 한도로 검사한
        // 이체가 11-18 전표로 남아 다음 날 한도까지 쓴다(재현 기록: docs/changes/08-account-status-6.md)
        Instant postedAt = Instant.now(clock);
        // 한도는 보내는 계좌를 잠근 뒤 센다. 락 전에 세면 동시 이체가 모두 같은 "오늘 보낸 합계"를 읽어 한도를 넘는다
        // (재현 기록: docs/changes/08-account-status-5.md)
        dailyTransferLimit.check(sender.getId(), won, postedAt);
        receiver.deposit(won);
        journalEntryRepository.save(JournalEntryEntity.transfer(sender.getId(), receiver.getId(), won, postedAt));
        return toResult(sender);
    }

    // 상태 변경도 입금·출금과 같은 계좌 행 락을 잡는다(사용자 결정). 락 없이 읽으면 해지가 잔액 0 을 읽은 뒤 들어온 입금을
    // 옛 잔액(0)으로 덮어써 입금이 사라진다. Hibernate 는 바뀐 필드만이 아니라 모든 컬럼을 UPDATE 하기 때문이다
    // 원장 줄만 남고 잔액 0 + CLOSED 라 V9 제약에도 걸리지 않는다
    // (재현 기록: docs/changes/08-account-status-3.md, AccountConcurrencyTest)
    @Transactional
    public AccountResult suspend(String accountNumber) {
        AccountEntity account = lockAccount(accountNumber);
        account.suspend();
        return toResult(account);
    }

    @Transactional
    public AccountResult reactivate(String accountNumber) {
        AccountEntity account = lockAccount(accountNumber);
        account.reactivate();
        return toResult(account);
    }

    @Transactional
    public AccountResult close(String accountNumber) {
        AccountEntity account = lockAccount(accountNumber);
        account.close();
        return toResult(account);
    }

    private AccountEntity lockAccount(String accountNumber) {
        return accountRepository
                .findForUpdateByAccountNumber(accountNumber)
                .orElseThrow(() -> new BusinessException(ErrorCode.ACCOUNT_NOT_FOUND));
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
