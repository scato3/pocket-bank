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

// 계정계의 돈 거래·계좌 상태 변경 서비스. 바깥에서는 AccountApi 를 거쳐 부른다
@Service
public class AccountService {

    private final AccountRepository accountRepository;
    private final JournalEntryRepository journalEntryRepository;
    private final DailyTransferLimit dailyTransferLimit;
    private final IdempotencyStore idempotencyStore;
    private final BusinessCalendar businessCalendar;
    private final Clock clock;

    public AccountService(
            AccountRepository accountRepository,
            JournalEntryRepository journalEntryRepository,
            DailyTransferLimit dailyTransferLimit,
            IdempotencyStore idempotencyStore,
            BusinessCalendar businessCalendar,
            Clock clock) {
        this.accountRepository = accountRepository;
        this.journalEntryRepository = journalEntryRepository;
        this.dailyTransferLimit = dailyTransferLimit;
        this.idempotencyStore = idempotencyStore;
        this.businessCalendar = businessCalendar;
        this.clock = clock;
    }

    // 키 선점·처리·결과 저장이 한 트랜잭션이다. 업무 오류면 함께 롤백돼 같은 키로 다시 오면 새로 처리한다
    // 잠금 순서: 멱등 키(선점) → 계좌. 같은 키의 뒤 요청은 선점에서 기다려 계좌 락까지 가지 않는다
    @Transactional
    public TransactionResult deposit(IdempotencyKey key, String accountNumber, BigDecimal amount) {
        return once(
                Scope.DEPOSIT,
                key,
                new MoneyRequest(accountNumber, IdempotencyStore.normalizeAmount(amount)),
                () -> performDeposit(accountNumber, amount));
    }

    @Transactional
    public TransactionResult withdraw(IdempotencyKey key, String accountNumber, BigDecimal amount) {
        return once(
                Scope.WITHDRAWAL,
                key,
                new MoneyRequest(accountNumber, IdempotencyStore.normalizeAmount(amount)),
                () -> performWithdrawal(accountNumber, amount));
    }

    @Transactional
    public TransactionResult transfer(
            IdempotencyKey key, String fromAccountNumber, String toAccountNumber, BigDecimal amount) {
        return once(
                Scope.TRANSFER,
                key,
                new TransferRequest(fromAccountNumber, toAccountNumber, IdempotencyStore.normalizeAmount(amount)),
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

    // 함정: perform… 은 같은 클래스 안에서 불려 프록시를 거치지 않는다. 거기 @Transactional 을 붙여도 무시된다
    private TransactionResult once(Scope scope, IdempotencyKey key, Record request, Supplier<TransactionResult> work) {
        Optional<TransactionResult> replay = idempotencyStore.claim(scope, key.value(), request);
        if (replay.isPresent()) {
            return replay.get();
        }
        TransactionResult result = work.get();
        idempotencyStore.complete(scope, key.value(), result);
        return result;
    }

    // 멱등 기록의 요청 내용. 필드 이름·순서가 해시에 들어가 바꾸면 예전 기록과 다른 요청이 된다
    // 고객 id 가 들어 있어 남이 같은 키를 보내면 다른 요청(409)이 된다. 빠지면 남의 개설 결과(계좌번호)를 돌려준다
    private record OpenRequest(UUID customerId, String ownerName) {}

    private record MoneyRequest(String accountNumber, String amount) {}

    private record TransferRequest(String fromAccountNumber, String toAccountNumber, String amount) {}

    private record CancelRequest(String accountNumber, UUID transactionNumber) {}

    // readOnly 로 두면 nextval 이 "read-only transaction" 오류로 실패한다
    // 시퀀스 번호는 롤백돼도 되돌아가지 않아 계좌번호에 빈칸이 생길 수 있다. 정상이다
    // 같은 키로 다시 오면 계좌를 새로 만들지 않고 첫 결과를 돌려준다
    @Transactional
    public AccountResult open(IdempotencyKey key, UUID customerId, String ownerName) {
        OpenRequest request = new OpenRequest(customerId, ownerName);
        Optional<AccountResult> replay = idempotencyStore.claimOpen(key.value(), request);
        if (replay.isPresent()) {
            return replay.get();
        }
        long sequence = accountRepository.nextAccountSequence();
        String accountNumber = AccountNumber.format(sequence);
        Instant now = Instant.now(clock);
        AccountEntity account = AccountEntity.open(accountNumber, customerId, ownerName, now);
        AccountResult result = toResult(accountRepository.save(account));
        idempotencyStore.completeOpen(key.value(), result);
        return result;
    }

    // 잔액 변경과 원장 저장은 바깥 트랜잭션 하나에서 일어난다. 잔액을 save 로 따로 커밋하면 원장 실패 때 잔액만 바뀐다
    // 잠그고 읽는다. 락 없이 읽으면 동시 입금이 같은 잔액에 더해 한쪽 변경이 사라진다
    private TransactionResult performDeposit(String accountNumber, BigDecimal amount) {
        AccountEntity account = lockAccount(accountNumber);
        BigDecimal won = account.deposit(amount);
        LocalDate accountingDate = businessCalendar.lockCurrentBusinessDate();
        JournalEntryEntity entry = journalEntryRepository.save(
                JournalEntryEntity.deposit(account.getId(), won, Instant.now(clock), accountingDate));
        return toTransactionResult(entry, null, account);
    }

    private TransactionResult performWithdrawal(String accountNumber, BigDecimal amount) {
        AccountEntity account = lockAccount(accountNumber);
        BigDecimal won = account.withdraw(amount);
        LocalDate accountingDate = businessCalendar.lockCurrentBusinessDate();
        JournalEntryEntity entry = journalEntryRepository.save(
                JournalEntryEntity.withdrawal(account.getId(), won, Instant.now(clock), accountingDate));
        return toTransactionResult(entry, null, account);
    }

    // 두 계좌를 요청 방향이 아니라 계좌번호 순서로 잠근다. 요청 방향대로 잠그면 A→B 와 B→A 가 데드락이 난다
    // 함정: 여러 계좌를 잠그는 곳은 모두 계좌번호 순서를 쓴다. id 순서와 섞으면 다시 데드락이 난다
    private TransactionResult performTransfer(String fromAccountNumber, String toAccountNumber, BigDecimal amount) {
        if (fromAccountNumber.equals(toAccountNumber)) {
            throw new BusinessException(ErrorCode.SAME_ACCOUNT_TRANSFER);
        }
        boolean senderFirst = fromAccountNumber.compareTo(toAccountNumber) < 0;
        AccountEntity first = lockAccount(senderFirst ? fromAccountNumber : toAccountNumber);
        AccountEntity second = lockAccount(senderFirst ? toAccountNumber : fromAccountNumber);
        AccountEntity sender = senderFirst ? first : second;
        AccountEntity receiver = senderFirst ? second : first;
        // 두 계좌 상태를 잔액보다 먼저 본다. 안 그러면 받는 계좌 해지를 잔액 부족보다 늦게 알린다
        sender.requireCanSend();
        receiver.requireCanReceiveTransfer();
        BigDecimal won = sender.withdraw(amount);
        // 거래 시각은 한 번만 읽어 한도 검사와 전표에 같이 쓴다. 따로 읽으면 한국 자정을 넘길 때 다음 날 한도까지 쓴다
        Instant postedAt = Instant.now(clock);
        // 한도는 보내는 계좌를 잠근 뒤 센다. 락 전에 세면 동시 이체가 같은 "오늘 보낸 합계"를 읽어 한도를 넘는다
        dailyTransferLimit.check(sender.getId(), won, postedAt);
        receiver.deposit(won);
        LocalDate accountingDate = businessCalendar.lockCurrentBusinessDate();
        JournalEntryEntity entry = journalEntryRepository.save(
                JournalEntryEntity.transfer(sender.getId(), receiver.getId(), won, postedAt, accountingDate));
        return toTransactionResult(entry, null, sender);
    }

    // 거래 취소: 거래한 영업일(회계일)에만, 전액. 이체는 보낸 계좌만 취소한다
    // 잠금 순서: 원전표 → 관련 계좌(계좌번호 순서) → 영업일. 동시 취소는 원전표 잠금에서 줄을 서고 뒤 요청은 REVERSED 로 거부된다
    private TransactionResult performCancel(String accountNumber, UUID transactionNumber) {
        JournalEntryEntity original = journalEntryRepository
                .findForUpdateByPublicId(transactionNumber)
                .orElseThrow(() -> new BusinessException(ErrorCode.TRANSACTION_NOT_FOUND));
        SortedMap<String, JournalLineEntity> customerLines = customerLinesByAccountNumber(original);
        JournalLineEntity requesterLine = customerLines.get(accountNumber);
        if (requesterLine == null) {
            throw new BusinessException(ErrorCode.TRANSACTION_NOT_FOUND);
        }
        // 받은 이체는 보낸 쪽이 취소한다. 타행 송금은 상대 은행에 간 돈이라 여기서 되돌리지 않는다
        if ((original.getEntryType() == EntryType.TRANSFER && requesterLine.getSide() == Side.CREDIT)
                || original.getEntryType() == EntryType.INTERBANK_TRANSFER) {
            throw new BusinessException(ErrorCode.TRANSACTION_NOT_CANCELABLE);
        }
        // 원전표만 보면 되는 검사는 계좌를 잠그기 전에 한다. 거부될 요청이 계좌 락을 잡지 않게 한다
        original.requireReversible();
        Map<String, AccountEntity> accounts = new HashMap<>();
        for (String number : customerLines.keySet()) { // 계좌번호 순서로 잠근다(데드락 방지)
            accounts.put(number, lockAccount(number));
        }
        LocalDate accountingDate = businessCalendar.lockCurrentBusinessDate();
        if (!original.getAccountingDate().equals(accountingDate)) {
            throw new BusinessException(ErrorCode.CANCEL_PERIOD_EXPIRED);
        }
        // 원거래의 대변 줄 계좌는 내보내고 차변 줄 계좌는 돌려받는다. 출금·입금과 같은 상태·잔액 규칙을 탄다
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
        JournalEntryEntity reversal = journalEntryRepository.save(original.reverse(Instant.now(clock), accountingDate));
        return toTransactionResult(reversal, original.getPublicId(), accounts.get(accountNumber));
    }

    // 원장 줄에는 계좌 id 만 있어 잠글 순서(계좌번호)를 정하려고 계좌번호를 따로 읽는다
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

    // 상대 계좌가 거부하면 코드 하나로 바꾼다. 원래 오류(잔액 부족, 정지)를 내보내면 상대 계좌의 잔액·상태가 새어 나간다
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

    // 상태 변경도 계좌 행 락을 잡는다. Hibernate 는 모든 컬럼을 UPDATE 해, 락 없이 읽으면 해지가 동시 입금을
    // 옛 잔액(0)으로 덮어써 입금이 사라진다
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

    private static TransactionResult toTransactionResult(
            JournalEntryEntity entry, UUID originalTransactionId, AccountEntity account) {
        return new TransactionResult(
                entry.getPublicId(), originalTransactionId, entry.getPostedAt(), toResult(account));
    }

    static AccountResult toResult(AccountEntity account) {
        return new AccountResult(
                account.getAccountNumber(),
                account.getOwnerName(),
                account.getBalance(),
                account.getStatus(),
                account.getOpenedAt());
    }
}
