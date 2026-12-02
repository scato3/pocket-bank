package com.pocketbank.account.domain;

import com.pocketbank.account.AccountResult;
import com.pocketbank.account.IdempotencyKey;
import com.pocketbank.account.TransactionResult;
import com.pocketbank.account.domain.IdempotencyStore.Scope;
import com.pocketbank.account.domain.JournalEntryEntity.EntryType;
import com.pocketbank.account.domain.JournalLineEntity.LedgerAccount;
import com.pocketbank.account.domain.JournalLineEntity.Side;
import com.pocketbank.shared.BusinessException;
import com.pocketbank.shared.ErrorCode;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

// 계정계 루트의 정문(AccountApi)이 부르려고 public 으로 둔다
@Service
public class AccountService {

    private final AccountRepository accountRepository;
    private final JournalEntryRepository journalEntryRepository;
    private final DailyTransferLimit dailyTransferLimit;
    private final IdempotencyStore idempotencyStore;
    private final Clock clock;

    public AccountService(
            AccountRepository accountRepository,
            JournalEntryRepository journalEntryRepository,
            DailyTransferLimit dailyTransferLimit,
            IdempotencyStore idempotencyStore,
            Clock clock) {
        this.accountRepository = accountRepository;
        this.journalEntryRepository = journalEntryRepository;
        this.dailyTransferLimit = dailyTransferLimit;
        this.idempotencyStore = idempotencyStore;
        this.clock = clock;
    }

    // 멱등키가 있는 돈 거래(레슨 9 사용자 결정). 같은 키로 다시 오면 처리하지 않고 첫 결과를 돌려준다
    // 키 선점·처리·결과 저장이 한 트랜잭션이다. 업무 오류면 함께 롤백돼 같은 키로 다시 오면 새로 처리한다
    // 잠금 순서: 멱등 키(선점) → 계좌. 같은 키의 뒤 요청은 선점에서 기다려 계좌 락까지 가지 않는다
    @Transactional
    public TransactionResult deposit(IdempotencyKey key, String accountNumber, BigDecimal amount) {
        return once(
                Scope.DEPOSIT,
                key,
                new MoneyRequest(accountNumber, normalize(amount)),
                () -> performDeposit(accountNumber, amount));
    }

    @Transactional
    public TransactionResult withdraw(IdempotencyKey key, String accountNumber, BigDecimal amount) {
        return once(
                Scope.WITHDRAWAL,
                key,
                new MoneyRequest(accountNumber, normalize(amount)),
                () -> performWithdrawal(accountNumber, amount));
    }

    @Transactional
    public TransactionResult transfer(
            IdempotencyKey key, String fromAccountNumber, String toAccountNumber, BigDecimal amount) {
        return once(
                Scope.TRANSFER,
                key,
                new TransferRequest(fromAccountNumber, toAccountNumber, normalize(amount)),
                () -> performTransfer(fromAccountNumber, toAccountNumber, amount));
    }

    @Transactional
    public TransactionResult cancel(IdempotencyKey key, String accountNumber, UUID transactionNumber) {
        return once(
                Scope.CANCEL,
                key,
                new CancelRequest(accountNumber, transactionNumber),
                () -> performCancel(accountNumber, transactionNumber));
    }

    // perform… 은 위 키 있는 메서드의 트랜잭션 안에서만 불린다. 같은 클래스 안에서 부르면 프록시를 거치지 않아,
    // 거기에 @Transactional 속성(readOnly 등)을 붙여도 조용히 무시된다
    private TransactionResult once(Scope scope, IdempotencyKey key, Record request, Supplier<TransactionResult> work) {
        Optional<TransactionResult> replay = idempotencyStore.claim(scope, key.value(), request);
        if (replay.isPresent()) {
            return replay.get();
        }
        TransactionResult result = work.get();
        idempotencyStore.complete(scope, key.value(), result);
        return result;
    }

    // 요청 해시용 금액 표기. 1000 과 1000.00 은 같은 요청이라 같은 문자열(1E+3)이 된다
    // 함정: toPlainString 으로 지수를 풀면 안 된다. 해시는 금액 검증보다 먼저 만들어, 1E+100000000 이 1억 자 문자열이 되어
    // OutOfMemoryError 가 났다(재현: AccountIdempotencyTest). toString 은 지수 표기를 유지해 입력 길이만큼만 나온다
    private static String normalize(BigDecimal amount) {
        return amount == null ? null : amount.stripTrailingZeros().toString();
    }

    // 멱등 기록의 요청 내용. 필드 이름과 순서가 해시에 들어가 바꾸면 예전 기록과 다른 요청이 된다(IdempotencyStore.hash)
    private record MoneyRequest(String accountNumber, String amount) {}

    private record TransferRequest(String fromAccountNumber, String toAccountNumber, String amount) {}

    private record CancelRequest(String accountNumber, UUID transactionNumber) {}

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

    // 잔액 변경과 원장 저장은 키 있는 메서드가 연 한 트랜잭션 안에서 일어난다. 원장 저장이 실패하면 잔액 변경도 롤백된다
    // 트랜잭션이 없으면 조회가 끝난 계좌는 영속성 컨텍스트에서 떨어져 잔액 변경이 저장되지 않고, 이를 save 로 메우면
    // 그 save 가 따로 커밋돼 원장 저장이 실패해도 잔액만 늘어난다 (AccountServiceTest 가 두 경우 모두 확인)
    // 잠그고 읽는다. 락 없이 읽으면 동시 입금이 같은 잔액에 더해 한쪽 변경이 사라진다(AccountConcurrencyTest)
    private TransactionResult performDeposit(String accountNumber, BigDecimal amount) {
        AccountEntity account = lockAccount(accountNumber);
        BigDecimal won = account.deposit(amount);
        JournalEntryEntity entry =
                journalEntryRepository.save(JournalEntryEntity.deposit(account.getId(), won, Instant.now(clock)));
        return toTransactionResult(entry, null, account);
    }

    // 트랜잭션과 락이 필요한 이유는 performDeposit 과 같다
    private TransactionResult performWithdrawal(String accountNumber, BigDecimal amount) {
        AccountEntity account = lockAccount(accountNumber);
        BigDecimal won = account.withdraw(amount);
        JournalEntryEntity entry =
                journalEntryRepository.save(JournalEntryEntity.withdrawal(account.getId(), won, Instant.now(clock)));
        return toTransactionResult(entry, null, account);
    }

    // 두 계좌를 요청 방향이 아니라 계좌번호 순서로 잠근다. 요청 방향대로 잠그면 A→B 와 B→A 가 서로 상대가 쥔 락을
    // 기다려 데드락이 난다(재현 기록: docs/changes/06-transfer-2.md, 양방향 100건 중 82건 40P01)
    // 순서는 모든 거래가 같기만 하면 된다. 잠그기 전에는 id 를 모르니 유일한 계좌번호를 쓴다
    // 함정: 여러 계좌를 잠그는 곳은 모두 계좌번호 순서를 쓴다. id 순서는 계좌번호 순서와 다를 수 있어 섞으면 다시 데드락이 난다
    private TransactionResult performTransfer(String fromAccountNumber, String toAccountNumber, BigDecimal amount) {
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
        JournalEntryEntity entry = journalEntryRepository.save(
                JournalEntryEntity.transfer(sender.getId(), receiver.getId(), won, postedAt));
        return toTransactionResult(entry, null, sender);
    }

    // 거래 취소(사용자 결정): 한국 날짜로 당일만, 전액. 이체는 보낸 계좌만 취소한다(받은 쪽이 되돌리면 남이 보낸 돈을 돌려보내는 일이 된다)
    // 잠금 순서: 원전표 → 관련 계좌(계좌번호 순서, transfer 와 같다). 이체 취소는 상대 계좌를 원전표에서 알아야 해 전표를 먼저 잠근다
    // 동시 취소는 원전표 잠금에서 줄을 서고, 뒤 요청은 REVERSED 를 읽어 거부된다. 전표를 잠그는 건 취소뿐이라 다른 거래와
    // 잠금 순서가 엇갈리지 않는다
    private TransactionResult performCancel(String accountNumber, UUID transactionNumber) {
        JournalEntryEntity original = journalEntryRepository
                .findForUpdateByPublicId(transactionNumber)
                .orElseThrow(() -> new BusinessException(ErrorCode.TRANSACTION_NOT_FOUND));
        SortedMap<String, JournalLineEntity> customerLines = customerLinesByAccountNumber(original);
        JournalLineEntity requesterLine = customerLines.get(accountNumber);
        if (requesterLine == null) {
            throw new BusinessException(ErrorCode.TRANSACTION_NOT_FOUND);
        }
        if (original.getEntryType() == EntryType.TRANSFER && requesterLine.getSide() == Side.CREDIT) {
            throw new BusinessException(ErrorCode.TRANSACTION_NOT_CANCELABLE);
        }
        // 원전표만 보면 되는 검사는 계좌를 잠그기 전에 한다. 거부될 요청이 계좌 락을 잡고 다른 거래를 기다리게 하지 않는다
        // 원전표 상태는 맨 끝 reverse() 에서 바꾼다(이유: JournalEntryEntity.requireReversible)
        original.requireReversible();
        Map<String, AccountEntity> accounts = new HashMap<>();
        for (String number : customerLines.keySet()) { // 계좌번호 순서(transfer 와 같다)
            accounts.put(number, lockAccount(number));
        }
        // 계좌를 잠근 뒤 읽은 시각으로 기간을 보고 역분개 전표에도 쓴다. 락을 기다리는 사이 한국 자정을 넘기면 거부된다
        Instant postedAt = Instant.now(clock);
        requireSameBankDay(original.getPostedAt(), postedAt);
        // 원거래에서 돈이 들어온 계좌(대변 줄)는 그만큼 내보내고, 나간 계좌(차변 줄)는 돌려받는다. 보통 출금·입금과 같은 상태·잔액 규칙이다
        // 내보내는 쪽을 먼저 한다. 어느 쪽이 실패해도 트랜잭션이 롤백된다. 순서는 어떤 오류를 먼저 알리는지만 정한다
        for (Map.Entry<String, JournalLineEntity> entry : customerLines.entrySet()) {
            if (entry.getValue().getSide() == Side.CREDIT) {
                boolean counterparty = !entry.getKey().equals(accountNumber);
                takeBack(accounts.get(entry.getKey()), entry.getValue().getAmount(), counterparty);
            }
        }
        for (Map.Entry<String, JournalLineEntity> entry : customerLines.entrySet()) {
            if (entry.getValue().getSide() == Side.DEBIT) {
                accounts.get(entry.getKey()).deposit(entry.getValue().getAmount());
            }
        }
        JournalEntryEntity reversal = journalEntryRepository.save(original.reverse(postedAt));
        return toTransactionResult(reversal, original.getPublicId(), accounts.get(accountNumber));
    }

    // 원장 줄에는 계좌 id 만 있어(JournalLineEntity) 잠글 순서를 정하려고 계좌번호만 따로 읽는다
    private SortedMap<String, JournalLineEntity> customerLinesByAccountNumber(JournalEntryEntity entry) {
        SortedMap<String, JournalLineEntity> lines = new TreeMap<>();
        for (JournalLineEntity line : entry.getLines()) {
            if (line.getLedgerAccount() != LedgerAccount.CUSTOMER_DEPOSIT) {
                continue;
            }
            String number = accountRepository
                    .findAccountNumberById(line.getAccountId())
                    .orElseThrow(() -> new IllegalStateException("ledger line points to a missing account"));
            lines.put(number, line);
        }
        return lines;
    }

    // 상대 계좌(이체 취소의 받은 계좌)가 거부하면 코드 하나로 바꾼다(사용자 결정). 원래 오류(잔액 부족, 정지)를 그대로 내보내면
    // 보낸 사람이 자기 계좌 문제로 읽고, 상대 계좌의 잔액·상태가 새어 나간다
    private static void takeBack(AccountEntity account, BigDecimal amount, boolean counterparty) {
        try {
            account.withdraw(amount);
        } catch (BusinessException rejected) {
            if (!counterparty) {
                throw rejected;
            }
            throw new BusinessException(ErrorCode.TRANSFER_CANCEL_REJECTED_BY_RECEIVER);
        }
    }

    private static void requireSameBankDay(Instant originalPostedAt, Instant now) {
        if (!LocalDate.ofInstant(originalPostedAt, DailyTransferLimit.BANK_ZONE)
                .equals(LocalDate.ofInstant(now, DailyTransferLimit.BANK_ZONE))) {
            throw new BusinessException(ErrorCode.CANCEL_PERIOD_EXPIRED);
        }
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
    private static TransactionResult toTransactionResult(
            JournalEntryEntity entry, UUID originalTransactionId, AccountEntity account) {
        return new TransactionResult(
                entry.getPublicId(), originalTransactionId, entry.getPostedAt(), toResult(account));
    }

    private static AccountResult toResult(AccountEntity account) {
        return new AccountResult(
                account.getAccountNumber(),
                account.getOwnerName(),
                account.getBalance(),
                account.getStatus(),
                account.getOpenedAt());
    }
}
