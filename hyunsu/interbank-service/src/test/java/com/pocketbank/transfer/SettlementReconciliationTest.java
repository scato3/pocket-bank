package com.pocketbank.transfer;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.github.tomakehurst.wiremock.http.Fault;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.pocketbank.TestcontainersConfiguration;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.batch.core.BatchStatus;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionTemplate;

// 정산 파일 대사 작업 전체: 파일 받기 → 검사 → 줄 싣기 → 우리 송금 건과 비교 → 불일치 기록·알림
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class SettlementReconciliationTest {

    // 다른 테스트가 만드는 송금(지금 시각)과 겹치지 않는 지난 날짜
    private static final LocalDate BASE_DATE = LocalDate.of(2000, 1, 1);
    private static final AtomicLong DAYS = new AtomicLong();
    // 문자열 순서로 어떤 무작위 요청 번호보다도 뒤
    private static final UUID LAST_ID = UUID.fromString("ffffffff-ffff-4fff-bfff-ffffffffffff");

    @RegisterExtension
    static WireMockExtension bank = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    @DynamicPropertySource
    static void bankUrl(DynamicPropertyRegistry registry) {
        registry.add("pocketbank.external-bank.base-url", bank::baseUrl);
    }

    @Autowired
    SettlementReconciliation reconciliation;

    @Autowired
    JdbcClient jdbcClient;

    // 함정: 이 서비스 커넥션은 자동 커밋이 꺼져 있다. 트랜잭션 없이 넣으면 커넥션을 돌려줄 때 롤백된다
    @Autowired
    TransactionTemplate transactionTemplate;

    @Autowired
    SettlementReconciliationProperties properties;

    @Autowired
    DataSource dataSource;

    @MockitoBean
    InterbankAlerts alerts;

    @Test
    void 파일과_다른_송금만_종류별로_기록하고_건수를_한_번_알린다() {
        LocalDate date = nextDate();
        UUID matched = transfer("SUCCEEDED", "700", at(date, "00:00:00"));
        UUID missingInBank = transfer("SUCCEEDED", "300", at(date, "23:59:59"));
        UUID failedOurs = transfer("FAILED", "200", at(date, "10:00:00"));
        UUID openOurs = transfer("UNKNOWN", "400", at(date, "11:00:00"));
        UUID amountDiffers = transfer("SUCCEEDED", "1000", at(date, "12:00:00"));
        // 한국 날짜로 다음 날 0시, 전날 23:59:59 는 이 정산일이 아니다
        transfer("SUCCEEDED", "900", at(date.plusDays(1), "00:00:00"));
        transfer("SUCCEEDED", "900", at(date.minusDays(1), "23:59:59"));
        UUID notInOurs = UUID.randomUUID();
        serve(
                date,
                file(
                        date,
                        Map.of(
                                matched,
                                "700",
                                failedOurs,
                                "200",
                                openOurs,
                                "400",
                                amountDiffers,
                                "1001",
                                notInOurs,
                                "500")));

        assertThat(reconciliation.reconcile(date)).isEqualTo(BatchStatus.COMPLETED);

        assertThat(mismatches(date))
                .containsExactlyInAnyOrder(
                        tuple(missingInBank, "MISSING_IN_BANK", "SUCCEEDED", "300", null),
                        tuple(notInOurs, "NOT_IN_OURS", null, null, "500"),
                        tuple(failedOurs, "NOT_SUCCEEDED_IN_OURS", "FAILED", "200", "200"),
                        tuple(openOurs, "NOT_SUCCEEDED_IN_OURS", "UNKNOWN", "400", "400"),
                        tuple(amountDiffers, "AMOUNT_DIFFERS", "SUCCEEDED", "1000", "1001"));
        verify(alerts).reportSettlementMismatch(5);
        assertThat(settlementFiles()).isEmpty();
    }

    @Test
    void 모두_맞으면_알리지_않는다() {
        LocalDate date = nextDate();
        UUID matched = transfer("SUCCEEDED", "700", at(date, "10:00:00"));
        transfer("FAILED", "300", at(date, "11:00:00"));
        serve(date, file(date, Map.of(matched, "700.0")));

        assertThat(reconciliation.reconcile(date)).isEqualTo(BatchStatus.COMPLETED);

        assertThat(mismatches(date)).isEmpty();
        verify(alerts, never()).reportSettlementMismatch(anyInt());
        verify(alerts, never()).reportSettlementFailed();
    }

    @Test
    void 끝난_정산일은_다시_돌리지_않는다() {
        LocalDate date = nextDate();
        transfer("SUCCEEDED", "300", at(date, "10:00:00"));
        serve(date, file(date, Map.of()));

        assertThat(reconciliation.reconcile(date)).isEqualTo(BatchStatus.COMPLETED);
        assertThat(reconciliation.reconcile(date)).isEqualTo(BatchStatus.COMPLETED);

        bank.verify(1, getRequestedFor(urlEqualTo("/settlements/" + date)));
        assertThat(mismatches(date)).hasSize(1);
        verify(alerts, times(1)).reportSettlementMismatch(1);
    }

    @Test
    void 파일이_아직_없으면_실패로_알리고_다음_회차에_이어서_끝낸다() {
        LocalDate date = nextDate();
        UUID missingInBank = transfer("SUCCEEDED", "300", at(date, "10:00:00"));
        bank.stubFor(get("/settlements/" + date).willReturn(aResponse().withStatus(404)));

        assertThat(reconciliation.reconcile(date)).isEqualTo(BatchStatus.FAILED);
        verify(alerts).reportSettlementFailed();
        assertThat(mismatches(date)).isEmpty();

        serve(date, file(date, Map.of()));
        assertThat(reconciliation.reconcile(date)).isEqualTo(BatchStatus.COMPLETED);
        assertThat(mismatches(date)).extracting(row -> row.toList().getFirst()).containsExactly(missingInBank);
    }

    @Test
    void 상대_은행이_기록을_잃은_날은_대사_불가로_한_번만_알리고_다시_받지_않는다() {
        LocalDate date = nextDate();
        transfer("SUCCEEDED", "300", at(date, "10:00:00"));
        bank.stubFor(get("/settlements/" + date)
                .willReturn(aResponse().withStatus(410).withBody("RECORDS_LOST")));

        assertThat(reconciliation.reconcile(date)).isEqualTo(BatchStatus.COMPLETED);
        assertThat(reconciliation.reconcile(date)).isEqualTo(BatchStatus.COMPLETED);

        bank.verify(1, getRequestedFor(urlEqualTo("/settlements/" + date)));
        verify(alerts, times(1)).reportSettlementRecordsLost();
        verify(alerts, never()).reportSettlementFailed();
        verify(alerts, never()).reportSettlementMismatch(anyInt());
        assertThat(mismatches(date)).isEmpty();
        assertThat(lineCount(date)).isZero();
    }

    @Test
    void 줄을_싣다_실패한_뒤_상대가_기록을_잃으면_실린_줄은_남기고_대사_불가로_끝낸다() throws Exception {
        LocalDate date = nextDate();
        List<UUID> lines = sortedIds(601);
        serve(date, file(date, lines));
        try (Connection other = dataSource.getConnection()) {
            insertLine(other, date, lines.get(549));
            assertThat(reconciliation.reconcile(date)).isEqualTo(BatchStatus.FAILED);
            other.rollback();
        }
        bank.stubFor(get("/settlements/" + date)
                .willReturn(aResponse().withStatus(410).withBody("RECORDS_LOST")));

        assertThat(reconciliation.reconcile(date)).isEqualTo(BatchStatus.COMPLETED);

        verify(alerts).reportSettlementRecordsLost();
        assertThat(lineCount(date)).isEqualTo(499);
        assertThat(mismatches(date)).isEmpty();
    }

    @Test
    void 본문_없는_410은_기록을_잃은_것으로_보지_않고_실패로_알린다() {
        LocalDate date = nextDate();
        bank.stubFor(get("/settlements/" + date).willReturn(aResponse().withStatus(410)));

        assertThat(reconciliation.reconcile(date)).isEqualTo(BatchStatus.FAILED);

        verify(alerts).reportSettlementFailed();
        verify(alerts, never()).reportSettlementRecordsLost();
    }

    @Test
    void 줄을_싣다_실패하면_다음_회차가_파일을_다시_받아_실린_줄_다음부터_이어서_끝낸다() throws Exception {
        LocalDate date = nextDate();
        List<UUID> lines = sortedIds(601);
        serve(date, file(date, lines));

        // 다른 트랜잭션이 550번째 줄을 넣고 커밋하지 않아, 두 번째 청크가 그 줄에서 락을 기다리다 실패한다
        try (Connection other = dataSource.getConnection()) {
            insertLine(other, date, lines.get(549));
            assertThat(reconciliation.reconcile(date)).isEqualTo(BatchStatus.FAILED);
            other.rollback();
        }
        assertThat(lineCount(date)).isEqualTo(499);

        // 실패해도 받은 파일은 지운다. 다음 회차가 다시 받아 처음 파일과 같은지 해시로 확인하고 잇는다
        assertThat(settlementFiles()).isEmpty();

        assertThat(reconciliation.reconcile(date)).isEqualTo(BatchStatus.COMPLETED);
        assertThat(lineCount(date)).isEqualTo(601);
    }

    @Test
    void 이어_싣는_사이_상대가_금액이_다른_파일을_다시_내면_싣지_않고_파일이_바뀌었다고_알린다() throws Exception {
        LocalDate date = nextDate();
        List<UUID> lines = sortedIds(601);
        String first = file(date, lines);
        serve(date, first);
        try (Connection other = dataSource.getConnection()) {
            insertLine(other, date, lines.get(549));
            assertThat(reconciliation.reconcile(date)).isEqualTo(BatchStatus.FAILED);
            other.rollback();
        }

        // 건수는 같고 이미 실린 첫 줄의 금액만 다른 파일
        serve(
                date,
                file(date, lines)
                        .replace("D," + lines.getFirst() + ",700", "D," + lines.getFirst() + ",800")
                        .replace("T,601,420700", "T,601,420800"));

        assertThat(reconciliation.reconcile(date)).isEqualTo(BatchStatus.FAILED);
        assertThat(mismatches(date)).isEmpty();
        assertThat(firstFileHash(date)).isEqualTo(sha256(first));
        verify(alerts).reportSettlementFileChanged();
    }

    @Test
    void 이어_싣는_사이_건수와_합계가_같은_다른_파일을_내면_싣지_않고_파일이_바뀌었다고_알린다() throws Exception {
        LocalDate date = nextDate();
        List<UUID> lines = sortedIds(601);
        String first = file(date, lines);
        serve(date, first);
        try (Connection other = dataSource.getConnection()) {
            insertLine(other, date, lines.get(549));
            assertThat(reconciliation.reconcile(date)).isEqualTo(BatchStatus.FAILED);
            other.rollback();
        }

        // 아직 싣지 않은 마지막 줄만 다른 요청 번호(금액 같음). 꼬리 건수·합계로는 구별되지 않는다
        List<UUID> swapped = new ArrayList<>(lines);
        swapped.set(600, LAST_ID);
        serve(date, file(date, swapped));

        assertThat(reconciliation.reconcile(date)).isEqualTo(BatchStatus.FAILED);
        assertThat(lineCount(date)).isEqualTo(499);
        assertThat(firstFileHash(date)).isEqualTo(sha256(first));
        verify(alerts).reportSettlementFileChanged();
    }

    @Test
    void 비교_단계가_다시_돌아도_같은_결과로_끝난다() {
        LocalDate date = nextDate();
        UUID missingInBank = transfer("SUCCEEDED", "300", at(date, "10:00:00"));
        // 앞 실행의 비교 단계가 불일치를 넣고 커밋한 뒤, 단계 완료를 기록하기 전에 멈춘 상황
        transactionTemplate.executeWithoutResult(
                tx -> jdbcClient.sql("""
                        INSERT INTO settlement_mismatches
                            (settlement_date, request_id, kind, our_status, our_amount, detected_at)
                        VALUES (?, ?, 'MISSING_IN_BANK', 'SUCCEEDED', 300, now())
                        """).params(date, missingInBank).update());
        serve(date, file(date, Map.of()));

        assertThat(reconciliation.reconcile(date)).isEqualTo(BatchStatus.COMPLETED);

        assertThat(mismatches(date)).hasSize(1);
        verify(alerts).reportSettlementMismatch(1);
    }

    @Test
    void 받다_끊기면_실패로_알리고_받던_파일을_남기지_않는다() {
        LocalDate date = nextDate();
        bank.stubFor(get("/settlements/" + date).willReturn(aResponse().withFault(Fault.MALFORMED_RESPONSE_CHUNK)));

        assertThat(reconciliation.reconcile(date)).isEqualTo(BatchStatus.FAILED);

        verify(alerts).reportSettlementFailed();
        assertThat(settlementFiles()).isEmpty();
    }

    @Test
    void 강제_종료된_실행이_남긴_파일은_다음_실행이_지운다() throws IOException {
        Files.createDirectories(properties.workDir());
        Files.writeString(properties.workDir().resolve("settlement-1999-01-01.csv.part"), "H,1999-01-01\nD,");
        Files.writeString(properties.workDir().resolve("settlement-1999-01-02.csv"), "H,1999-01-02\nT,0,0\n");
        LocalDate date = nextDate();
        serve(date, file(date, Map.of()));

        assertThat(reconciliation.reconcile(date)).isEqualTo(BatchStatus.COMPLETED);

        assertThat(settlementFiles()).isEmpty();
    }

    @Test
    void 다_실은_뒤_비교만_실패한_날은_다시_받지_않아_상대가_기록을_잃어도_끝낸다() throws Exception {
        LocalDate date = nextDate();
        UUID missingInBank = transfer("SUCCEEDED", "300", at(date, "10:00:00"));
        UUID matched = transfer("SUCCEEDED", "700", at(date, "11:00:00"));
        serve(date, file(date, Map.of(matched, "700")));
        // 다른 트랜잭션이 같은 불일치 행을 넣고 커밋하지 않아, 비교 단계가 락 대기 상한으로 실패한다
        try (Connection other = dataSource.getConnection()) {
            try (PreparedStatement statement = other.prepareStatement(
                    "INSERT INTO settlement_mismatches (settlement_date, request_id, kind, detected_at)"
                            + " VALUES (?, ?, 'MISSING_IN_BANK', now())")) {
                statement.setObject(1, date);
                statement.setObject(2, missingInBank);
                statement.executeUpdate();
            }
            assertThat(reconciliation.reconcile(date)).isEqualTo(BatchStatus.FAILED);
            other.rollback();
        }
        assertThat(lineCount(date)).isEqualTo(1);

        // 그 사이 상대 은행이 다시 떠 그날 기록을 잃었다
        bank.stubFor(get("/settlements/" + date)
                .willReturn(aResponse().withStatus(410).withBody("RECORDS_LOST")));

        assertThat(reconciliation.reconcile(date)).isEqualTo(BatchStatus.COMPLETED);
        assertThat(mismatches(date)).extracting(row -> row.toList().getFirst()).containsExactly(missingInBank);
    }

    @Test
    void 줄바꿈만_다른_같은_파일을_다시_받으면_이어서_끝낸다() throws Exception {
        LocalDate date = nextDate();
        List<UUID> lines = sortedIds(601);
        serve(date, file(date, lines));
        try (Connection other = dataSource.getConnection()) {
            insertLine(other, date, lines.get(549));
            assertThat(reconciliation.reconcile(date)).isEqualTo(BatchStatus.FAILED);
            other.rollback();
        }

        serve(date, file(date, lines).replace("\n", "\r\n"));

        assertThat(reconciliation.reconcile(date)).isEqualTo(BatchStatus.COMPLETED);
        assertThat(lineCount(date)).isEqualTo(601);
        verify(alerts, never()).reportSettlementFileChanged();
    }

    @Test
    void 처음_받은_파일이_깨졌으면_고친_파일로_끝낸다() {
        LocalDate date = nextDate();
        UUID matched = transfer("SUCCEEDED", "700", at(date, "10:00:00"));
        serve(date, "H," + date + "\nD," + matched + ",700\nT,1,800\n");
        assertThat(reconciliation.reconcile(date)).isEqualTo(BatchStatus.FAILED);

        serve(date, file(date, Map.of(matched, "700")));

        assertThat(reconciliation.reconcile(date)).isEqualTo(BatchStatus.COMPLETED);
        assertThat(mismatches(date)).isEmpty();
        verify(alerts, never()).reportSettlementFileChanged();
    }

    @Test
    void 꼬리가_맞지_않거나_줄이_깨진_파일은_싣지_않고_실패로_알린다() {
        UUID line = UUID.randomUUID();
        List<String> broken = List.of(
                // 잘린 파일: 꼬리 없음
                "D," + line + ",700\n",
                // 건수가 다르다
                "D," + line + ",700\nT,2,700\n",
                // 합계가 다르다
                "D," + line + ",700\nT,1,800\n",
                // 금액 열보다 길다
                "D," + line + ",12345678901234567890\nT,1,12345678901234567890\n",
                // 원 단위가 아니다
                "D," + line + ",700.5\nT,1,700.5\n",
                // 요청 번호가 아니다
                "D,r-1,700\nT,1,700\n",
                // 요청 번호가 표준 표기(소문자)가 아니다
                "D," + line.toString().toUpperCase() + ",700\nT,1,700\n",
                // 같은 요청 번호가 두 번
                "D," + line + ",700\nD," + line + ",700\nT,2,1400\n",
                // 요청 번호 오름차순이 아니다
                "D,00000000-0000-4000-8000-000000000002,700\nD,00000000-0000-4000-8000-000000000001,700\nT,2,1400\n",
                // 꼬리 뒤에 줄이 더 있다
                "T,0,0\nD," + line + ",700\n");
        for (String body : broken) {
            LocalDate date = nextDate();
            serve(date, "H," + date + "\n" + body);

            assertThat(reconciliation.reconcile(date)).as(body).isEqualTo(BatchStatus.FAILED);
            assertThat(lineCount(date)).as(body).isZero();
        }
        LocalDate otherHeader = nextDate();
        serve(otherHeader, "H," + otherHeader.minusDays(1) + "\nT,0,0\n");
        assertThat(reconciliation.reconcile(otherHeader)).isEqualTo(BatchStatus.FAILED);

        verify(alerts, times(broken.size() + 1)).reportSettlementFailed();
        verify(alerts, never()).reportSettlementMismatch(anyInt());
    }

    @Test
    void 청크보다_긴_파일도_끝줄이_틀리면_앞줄까지_하나도_싣지_않는다() {
        List<String> lastLines = List.of(
                // 바로 앞 줄과 같은 요청 번호(정렬된 파일에서 중복은 이웃한다). 앞 청크가 커밋된 뒤라 DB 제약으로는 늦다
                "PREVIOUS,700",
                // 금액 열보다 길다
                LAST_ID + ",12345678901234567890");
        for (String last : lastLines) {
            LocalDate date = nextDate();
            StringBuilder content = new StringBuilder("H," + date + "\n");
            BigDecimal total = BigDecimal.ZERO;
            List<UUID> ids = sortedIds(600);
            for (UUID id : ids) {
                content.append("D,").append(id).append(",700\n");
                total = total.add(new BigDecimal("700"));
            }
            String[] fields = last.replace("PREVIOUS", ids.getLast().toString()).split(",");
            content.append("D,").append(fields[0]).append(',').append(fields[1]).append('\n');
            total = total.add(new BigDecimal(fields[1]));
            serve(date, content.append("T,601,").append(total).append('\n').toString());

            assertThat(reconciliation.reconcile(date)).as(last).isEqualTo(BatchStatus.FAILED);
            assertThat(lineCount(date)).as(last).isZero();
        }
    }

    // 끝난 정산일은 다시 돌지 않아 테스트마다 다른 정산일을 쓴다. 앞뒤 날짜에 넣은 송금이 겹치지 않게 사흘씩 띄운다
    private static LocalDate nextDate() {
        return BASE_DATE.plusDays(DAYS.getAndAdd(3));
    }

    // 정산일 date 의 한국 시각 time
    private static Instant at(LocalDate date, String time) {
        return date.atTime(LocalTime.parse(time))
                .atZone(ZoneId.of("Asia/Seoul"))
                .toInstant();
    }

    private UUID transfer(String status, String amount, Instant at) {
        UUID publicId = UUID.randomUUID();
        boolean completed = status.equals("SUCCEEDED") || status.equals("FAILED");
        transactionTemplate.executeWithoutResult(tx -> jdbcClient
                .sql("""
                        INSERT INTO interbank_transfers (public_id, idempotency_key, request_hash, customer_id,
                            from_account_number, to_bank_code, to_account_number, amount, status, requested_at,
                            completed_at)
                        VALUES (?, ?, ?, '00000000-0000-0000-0000-00000000c0de', '100-0000000001', '088',
                            '100-0000000002', ?, ?, ?, ?)
                        """)
                .params(
                        publicId,
                        publicId.toString(),
                        "0".repeat(64),
                        new BigDecimal(amount),
                        status,
                        Timestamp.from(at),
                        completed ? Timestamp.from(at) : null)
                .update());
        return publicId;
    }

    // 정산 파일 규격: 요청 번호 문자열 오름차순
    private static List<UUID> sortedIds(int count) {
        return Stream.generate(UUID::randomUUID)
                .limit(count)
                .sorted(Comparator.comparing(UUID::toString))
                .collect(java.util.stream.Collectors.toCollection(ArrayList::new));
    }

    private static String file(LocalDate date, List<UUID> requestIds) {
        StringBuilder file = new StringBuilder("H," + date + "\n");
        for (UUID requestId : requestIds) {
            file.append("D,").append(requestId).append(",700\n");
        }
        return file.append("T,")
                .append(requestIds.size())
                .append(',')
                .append(700L * requestIds.size())
                .append('\n')
                .toString();
    }

    private static void insertLine(Connection connection, LocalDate date, UUID requestId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "INSERT INTO settlement_lines (settlement_date, request_id, amount) VALUES (?, ?, 700)")) {
            statement.setObject(1, date);
            statement.setObject(2, requestId);
            statement.executeUpdate();
        }
    }

    private static String file(LocalDate date, Map<UUID, String> lines) {
        StringBuilder file = new StringBuilder("H," + date + "\n");
        BigDecimal total = BigDecimal.ZERO;
        Map<UUID, String> sorted = new TreeMap<>(Comparator.comparing(UUID::toString));
        sorted.putAll(lines);
        for (Map.Entry<UUID, String> line : sorted.entrySet()) {
            file.append("D,")
                    .append(line.getKey())
                    .append(',')
                    .append(line.getValue())
                    .append('\n');
            total = total.add(new BigDecimal(line.getValue()));
        }
        return file.append("T,")
                .append(lines.size())
                .append(',')
                .append(total)
                .append('\n')
                .toString();
    }

    private static void serve(LocalDate date, String content) {
        bank.stubFor(get("/settlements/" + date)
                .willReturn(aResponse().withHeader("Content-Type", "text/csv").withBody(content)));
    }

    private List<org.assertj.core.groups.Tuple> mismatches(LocalDate date) {
        return jdbcClient
                .sql("""
                        SELECT request_id, kind, our_status, our_amount::text AS our_amount,
                            bank_amount::text AS bank_amount
                        FROM settlement_mismatches WHERE settlement_date = ?
                        """)
                .param(date)
                .query((rs, n) -> tuple(
                        rs.getObject("request_id", UUID.class),
                        rs.getString("kind"),
                        rs.getString("our_status"),
                        rs.getString("our_amount"),
                        rs.getString("bank_amount")))
                .list();
    }

    private String firstFileHash(LocalDate date) {
        return jdbcClient
                .sql("SELECT sha256 FROM settlement_files WHERE settlement_date = ?")
                .param(date)
                .query(String.class)
                .single();
    }

    private static String sha256(String content) throws NoSuchAlgorithmException {
        return HexFormat.of()
                .formatHex(MessageDigest.getInstance("SHA-256").digest(content.getBytes(StandardCharsets.UTF_8)));
    }

    // 작업 폴더에 남은 정산 파일(.part 포함)
    private List<Path> settlementFiles() {
        if (!Files.isDirectory(properties.workDir())) {
            return List.of();
        }
        try (Stream<Path> files = Files.list(properties.workDir())) {
            return files.filter(f -> f.getFileName().toString().startsWith("settlement-"))
                    .toList();
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private int lineCount(LocalDate date) {
        return jdbcClient
                .sql("SELECT count(*) FROM settlement_lines WHERE settlement_date = ?")
                .param(date)
                .query(Integer.class)
                .single();
    }
}
