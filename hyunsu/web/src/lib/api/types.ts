// 채널계 공통 응답. 성공이면 code 가 "SUCCESS", 실패면 오류 코드이고 data 는 보통 null
export type ApiResponse<T> = {
  code: string;
  message: string;
  data: T;
};

export type AccountStatus = "ACTIVE" | "SUSPENDED" | "CLOSED";

export type Account = {
  accountNumber: string;
  ownerName: string;
  balance: number;
  status: AccountStatus;
  openedAt: string;
};

export type TransactionType =
  | "DEPOSIT"
  | "WITHDRAWAL"
  | "TRANSFER_IN"
  | "TRANSFER_OUT"
  | "DEPOSIT_CANCELED"
  | "WITHDRAWAL_CANCELED"
  | "TRANSFER_IN_CANCELED"
  | "TRANSFER_OUT_CANCELED"
  | "INTERBANK_TRANSFER_OUT";

export type TransactionItem = {
  transactionId: string;
  type: TransactionType;
  amount: number;
  postedAt: string;
};

export type Transactions = {
  items: TransactionItem[];
  nextCursor: string | null;
};

export type TransactionResult = {
  transactionId: string;
  originalTransactionId: string | null;
  postedAt: string;
  account: Account;
};
