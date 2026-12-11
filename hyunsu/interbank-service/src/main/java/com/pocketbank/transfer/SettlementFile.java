package com.pocketbank.transfer;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.UUID;

// 상대 은행 정산 파일 규격: 머리 "H,정산일" · 완료 송금 "D,요청 번호,원 단위 금액"(요청 번호 문자열 오름차순) · 꼬리 "T,건수,합계"
final class SettlementFile {

    static final String SETTLEMENT_ZONE_ID = "Asia/Seoul";
    // 함정: 상대 은행은 요청 시각을 한국 날짜로 잘라 정산일을 정한다. 우리 송금 건도 같은 기준으로 모은다
    static final ZoneId SETTLEMENT_ZONE = ZoneId.of(SETTLEMENT_ZONE_ID);

    private static final String PREFIX = "settlement-";

    private SettlementFile() {}

    // 검사를 통과한 파일만 이 이름으로 옮긴다
    static Path path(Path workDir, LocalDate date) {
        return workDir.resolve(PREFIX + date + ".csv");
    }

    static Path partPath(Path workDir, LocalDate date) {
        return workDir.resolve(PREFIX + date + ".csv.part");
    }

    // 작업 폴더의 정산 파일(받다 만 .part 포함)을 모두 지운다
    static void deleteAll(Path workDir) throws IOException {
        if (!Files.isDirectory(workDir)) {
            return;
        }
        try (DirectoryStream<Path> files = Files.newDirectoryStream(workDir, PREFIX + "*")) {
            for (Path file : files) {
                Files.deleteIfExists(file);
            }
        }
    }

    // 함정: 한 줄이라도 틀리면 파일 전체를 거절한다. 일부만 싣고 대사하면 빠진 줄이 전부 "상대에 없음"이 된다
    // 예외 메시지에는 줄 번호만 둔다. 줄 내용은 작업 실행 기록(exit_message)에 그대로 남는다
    static Summary verify(Path file, LocalDate date) {
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            if (!("H," + date).equals(reader.readLine())) {
                throw invalid(1, "header");
            }
            String previousRequestId = null;
            long count = 0;
            BigDecimal total = BigDecimal.ZERO;
            int number = 1;
            for (String line = reader.readLine(); line != null; line = reader.readLine()) {
                number++;
                String[] fields = line.split(",", -1);
                if (fields.length == 3 && fields[0].equals("T")) {
                    if (reader.readLine() != null) {
                        throw invalid(number + 1, "line after trailer");
                    }
                    if (!fields[1].equals(String.valueOf(count))
                            || parseAmount(fields[2], number).compareTo(total) != 0) {
                        throw invalid(number, "trailer count or total");
                    }
                    return new Summary(count, total);
                }
                SettlementLine data = parse(fields, date, number);
                // 앞 줄과만 비교해 중복과 순서를 함께 본다. 파일이 커도 메모리가 늘지 않는다
                if (previousRequestId != null && fields[1].compareTo(previousRequestId) <= 0) {
                    throw invalid(number, "request id order");
                }
                previousRequestId = fields[1];
                count++;
                total = total.add(data.amount());
            }
            throw invalid(number, "missing trailer");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    // 검사한 파일의 한 줄. 머리·꼬리는 null(싣지 않음)
    static SettlementLine dataLine(String line, LocalDate date) {
        String[] fields = line.split(",", -1);
        return fields[0].equals("D") ? parse(fields, date, 0) : null;
    }

    private static SettlementLine parse(String[] fields, LocalDate date, int number) {
        if (fields.length != 3 || !fields[0].equals("D")) {
            throw invalid(number, "data line");
        }
        try {
            BigDecimal amount = parseAmount(fields[2], number);
            if (amount.signum() <= 0) {
                throw invalid(number, "amount");
            }
            return new SettlementLine(date, UUID.fromString(fields[1]), amount);
        } catch (IllegalArgumentException e) {
            throw invalid(number, "request id");
        }
    }

    // 원 단위만 받는다. 700.0 은 700 이고 700.5 는 거절한다. 자릿수는 금액 열(NUMERIC(19, 0))에 맞춘다
    private static BigDecimal parseAmount(String value, int number) {
        try {
            BigDecimal amount = new BigDecimal(value);
            if (amount.stripTrailingZeros().scale() > 0) {
                throw invalid(number, "amount scale");
            }
            if (amount.precision() - amount.scale() > 19) {
                throw invalid(number, "amount digits");
            }
            return amount;
        } catch (NumberFormatException e) {
            throw invalid(number, "amount");
        }
    }

    // 파일에 실린 완료 송금의 건수·합계(꼬리)
    record Summary(long count, BigDecimal total) {}

    private static IllegalStateException invalid(int line, String reason) {
        return new IllegalStateException("settlement file invalid line=" + line + " reason=" + reason);
    }
}
