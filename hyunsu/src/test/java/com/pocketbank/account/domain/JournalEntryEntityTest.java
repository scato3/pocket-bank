package com.pocketbank.account.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.pocketbank.account.domain.JournalEntryEntity.EntryType;
import com.pocketbank.account.domain.JournalLineEntity.LedgerAccount;
import com.pocketbank.account.domain.JournalLineEntity.Side;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class JournalEntryEntityTest {

    private static final Instant NOW = Instant.parse("2026-11-25T00:00:00Z");

    @Test
    void 입금_전표는_차변_현금과_대변_고객예금_두_줄이다() {
        JournalEntryEntity entry = JournalEntryEntity.deposit(7L, new BigDecimal("1000"), NOW);

        assertThat(entry.getEntryType()).isEqualTo(EntryType.DEPOSIT);
        assertThat(entry.getPostedAt()).isEqualTo(NOW);
        List<JournalLineEntity> lines = entry.getLines();
        assertThat(lines).hasSize(2);

        JournalLineEntity cash = lines.get(0);
        assertThat(cash.getLedgerAccount()).isEqualTo(LedgerAccount.CASH);
        assertThat(cash.getSide()).isEqualTo(Side.DEBIT);
        assertThat(cash.getAccountId()).isNull();
        assertThat(cash.getAmount()).isEqualByComparingTo("1000");

        JournalLineEntity deposit = lines.get(1);
        assertThat(deposit.getLedgerAccount()).isEqualTo(LedgerAccount.CUSTOMER_DEPOSIT);
        assertThat(deposit.getSide()).isEqualTo(Side.CREDIT);
        assertThat(deposit.getAccountId()).isEqualTo(7L);
        assertThat(deposit.getAmount()).isEqualByComparingTo("1000");
    }

    @Test
    void 줄은_자기_전표를_가리킨다() {
        // 외래 키(journal_entry_id)는 줄 쪽이 저장한다. 줄에 전표를 이어 주지 않으면 INSERT 가 NOT NULL 로 실패한다
        JournalEntryEntity entry = JournalEntryEntity.deposit(7L, new BigDecimal("1000"), NOW);

        assertThat(entry.getLines())
                .allSatisfy(line -> assertThat(line.getJournalEntry()).isSameAs(entry));
    }

    @Test
    void 전표_시각은_마이크로초까지만_남긴다() {
        JournalEntryEntity entry =
                JournalEntryEntity.deposit(7L, new BigDecimal("1000"), Instant.parse("2026-11-25T01:02:03.123456789Z"));

        assertThat(entry.getPostedAt()).isEqualTo(Instant.parse("2026-11-25T01:02:03.123456Z"));
    }

    @Test
    void 밖에서_줄_목록을_바꿀_수_없다() {
        // 원장은 추가만 한다. 받은 목록으로 줄을 빼거나 넣을 수 있으면 저장 전 전표가 몰래 바뀐다
        JournalEntryEntity entry = JournalEntryEntity.deposit(7L, new BigDecimal("1000"), NOW);

        assertThatThrownBy(() -> entry.getLines().clear()).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void 금액이나_시각이_없으면_만들_수_없다() {
        assertThatThrownBy(() -> JournalEntryEntity.deposit(7L, null, NOW))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> JournalEntryEntity.deposit(7L, new BigDecimal("1000"), null))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
