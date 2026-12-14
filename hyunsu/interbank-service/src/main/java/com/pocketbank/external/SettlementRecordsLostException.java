package com.pocketbank.external;

// 상대 은행이 그 정산일 기록을 잃어 정산 파일을 줄 수 없다고 답했다(410 RECORDS_LOST). 다시 받아도 바뀌지 않는다
public class SettlementRecordsLostException extends IllegalStateException {

    SettlementRecordsLostException() {
        super("settlement records lost by the bank");
    }
}
