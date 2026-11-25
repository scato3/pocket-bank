package com.pocketbank.account.domain;

import com.pocketbank.account.domain.JournalLineEntity.LedgerAccount;
import com.pocketbank.account.domain.JournalLineEntity.Side;
import jakarta.persistence.CascadeType;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.OneToMany;
import jakarta.persistence.OrderBy;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

// 원장은 추가만 한다: 만든 뒤 바꾸는 메서드를 두지 않는다. 취소도 반대 방향의 새 전표로 남긴다
@Entity
@Table(name = "journal_entries")
class JournalEntryEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Enumerated(EnumType.STRING)
    @Column(name = "entry_type", nullable = false, updatable = false, length = 20)
    private EntryType entryType;

    @Column(name = "posted_at", nullable = false, updatable = false)
    private Instant postedAt;

    // PERSIST 만 건다. ALL 에 들어 있는 REMOVE 는 전표를 지울 때 줄까지 지운다(원장은 지우지 않는다)
    // 순서를 정하지 않으면 DB 는 디스크에 놓인 순서로 돌려준다(id 와 다를 수 있다. JournalEntryRepositoryTest 가 확인)
    @OneToMany(mappedBy = "journalEntry", cascade = CascadeType.PERSIST)
    @OrderBy("id")
    private List<JournalLineEntity> lines = new ArrayList<>();

    protected JournalEntryEntity() {}

    // 고객이 맡긴 돈은 은행이 돌려줘야 할 부채라 대변 고객예금, 들어온 현금은 자산이라 차변
    static JournalEntryEntity deposit(long accountId, BigDecimal amount, Instant postedAt) {
        if (amount == null) {
            throw new IllegalArgumentException("amount must not be null");
        }
        if (postedAt == null) {
            throw new IllegalArgumentException("postedAt must not be null");
        }
        JournalEntryEntity entry = new JournalEntryEntity();
        entry.entryType = EntryType.DEPOSIT;
        entry.postedAt = postedAt.truncatedTo(ChronoUnit.MICROS); // 이유는 AccountEntity.open 과 같다
        entry.lines.add(new JournalLineEntity(entry, LedgerAccount.CASH, null, Side.DEBIT, amount));
        entry.lines.add(new JournalLineEntity(entry, LedgerAccount.CUSTOMER_DEPOSIT, accountId, Side.CREDIT, amount));
        return entry;
    }

    Long getId() {
        return id;
    }

    EntryType getEntryType() {
        return entryType;
    }

    Instant getPostedAt() {
        return postedAt;
    }

    List<JournalLineEntity> getLines() {
        return List.copyOf(lines);
    }

    // 값을 추가하면 V3 의 ck_journal_entries_entry_type 도 새 마이그레이션으로 함께 바꾼다
    enum EntryType {
        DEPOSIT
    }
}
