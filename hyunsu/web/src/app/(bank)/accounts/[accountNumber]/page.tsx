"use client";

import { useSuspenseQuery } from "@tanstack/react-query";
import { useParams } from "next/navigation";
import { Suspense, useState } from "react";
import { toast } from "sonner";
import { accountsQuery, transactionsQuery, useDeposit, useTransfer } from "@/features/accounts/api";
import { useIdempotencyKey } from "@/features/accounts/use-idempotency-key";
import type { TransactionType } from "@/lib/api/types";
import { formatWon, parseWon } from "@/lib/format";

const TYPE_LABEL: Record<TransactionType, string> = {
  DEPOSIT: "입금",
  WITHDRAWAL: "출금",
  TRANSFER_IN: "받은 이체",
  TRANSFER_OUT: "보낸 이체",
  DEPOSIT_CANCELED: "입금 취소",
  WITHDRAWAL_CANCELED: "출금 취소",
  TRANSFER_IN_CANCELED: "받은 이체 취소",
  TRANSFER_OUT_CANCELED: "보낸 이체 취소",
  INTERBANK_TRANSFER_OUT: "타행 송금",
};

const OUTGOING: TransactionType[] = ["WITHDRAWAL", "TRANSFER_OUT", "DEPOSIT_CANCELED", "TRANSFER_IN_CANCELED", "INTERBANK_TRANSFER_OUT"];

export default function AccountPage() {
  const { accountNumber } = useParams<{ accountNumber: string }>();
  return (
    <Suspense fallback={<p>불러오는 중…</p>}>
      <AccountDetail accountNumber={accountNumber} />
    </Suspense>
  );
}

function AccountDetail({ accountNumber }: { accountNumber: string }) {
  const { data: accounts } = useSuspenseQuery(accountsQuery);
  const account = accounts.find((a) => a.accountNumber === accountNumber);
  if (!account) {
    return <p>계좌를 찾을 수 없어요.</p>;
  }
  return (
    <>
      <section className="mb-6 rounded-xl bg-white p-6 shadow">
        <p className="text-sm text-gray-500">
          {account.ownerName} · {account.accountNumber}
        </p>
        <p className="mt-2 text-3xl font-bold">{formatWon(account.balance)}</p>
      </section>
      <DepositForm accountNumber={accountNumber} />
      <TransferForm accountNumber={accountNumber} />
      <History accountNumber={accountNumber} />
    </>
  );
}

// 숫자와 쉼표만 받는다. "10000.50" 같은 붙여넣기를 숫자만 남겨 1,000,050 으로 바꾸지 않고 통째로 거부한다
function AmountInput({ value, onChange, readOnly }: { value: string; onChange: (value: string) => void; readOnly: boolean }) {
  return (
    <input
      className="rounded-lg border px-3 py-2 read-only:bg-gray-100"
      inputMode="numeric"
      placeholder="금액(원)"
      value={value ? Number(value).toLocaleString("ko-KR") : ""}
      readOnly={readOnly}
      onChange={(event) => {
        const raw = event.target.value;
        if (/^[0-9,]*$/.test(raw) && raw.replace(/,/g, "").length <= 15) {
          onChange(raw.replace(/,/g, ""));
        }
      }}
    />
  );
}

// 결과를 모를 때: 입력을 잠가 같은 내용·같은 키로만 다시 보내게 한다. 새 거래는 내역을 확인한 고객이 직접 연다
function UncertainNotice({ onRenew }: { onRenew: () => void }) {
  return (
    <div className="rounded-lg bg-amber-50 p-3 text-sm text-amber-800">
      앞 요청의 결과를 확인하지 못했어요. 같은 내용으로 다시 보내면 한 번만 처리돼요.
      <button type="button" className="ml-2 underline" onClick={onRenew}>
        거래 내역을 확인했고 새로 보낼게요
      </button>
    </div>
  );
}

// 실제 현금이 들어왔다고 보고 입금을 기록한다
function DepositForm({ accountNumber }: { accountNumber: string }) {
  const [amount, setAmount] = useState("");
  const { key, uncertain, settle, renew } = useIdempotencyKey();
  const deposit = useDeposit(accountNumber);
  return (
    <form
      className="mb-4 flex flex-col gap-2 rounded-xl bg-white p-4 shadow"
      onSubmit={(event) => {
        event.preventDefault();
        const won = parseWon(amount);
        if (won === null) {
          toast.error("금액을 확인해 주세요");
          return;
        }
        deposit.mutate(
          { amount: won, key },
          {
            onSuccess: () => {
              toast.success(`${formatWon(won)} 입금했어요`);
              setAmount("");
            },
            onSettled: (_data, error) => settle(error),
          },
        );
      }}
    >
      <h2 className="font-semibold">입금</h2>
      <AmountInput value={amount} onChange={setAmount} readOnly={uncertain} />
      {uncertain && <UncertainNotice onRenew={renew} />}
      <button className="rounded-lg bg-blue-600 py-2 text-white disabled:opacity-50" disabled={deposit.isPending}>
        입금하기
      </button>
    </form>
  );
}

function TransferForm({ accountNumber }: { accountNumber: string }) {
  const [to, setTo] = useState("");
  const [amount, setAmount] = useState("");
  const { key, uncertain, settle, renew } = useIdempotencyKey();
  const transfer = useTransfer(accountNumber);
  return (
    <form
      className="mb-6 flex flex-col gap-2 rounded-xl bg-white p-4 shadow"
      onSubmit={(event) => {
        event.preventDefault();
        const won = parseWon(amount);
        if (won === null || !to) {
          toast.error("받는 계좌와 금액을 확인해 주세요");
          return;
        }
        transfer.mutate(
          { toAccountNumber: to.trim(), amount: won, key },
          {
            onSuccess: () => {
              toast.success(`${formatWon(won)} 보냈어요`);
              setAmount("");
            },
            onSettled: (_data, error) => settle(error),
          },
        );
      }}
    >
      <h2 className="font-semibold">송금</h2>
      <input
        className="rounded-lg border px-3 py-2 read-only:bg-gray-100"
        placeholder="받는 계좌번호 (예: 100-0000000002)"
        value={to}
        readOnly={uncertain}
        onChange={(event) => setTo(event.target.value)}
      />
      <AmountInput value={amount} onChange={setAmount} readOnly={uncertain} />
      {uncertain && <UncertainNotice onRenew={renew} />}
      <button className="rounded-lg bg-blue-600 py-2 text-white disabled:opacity-50" disabled={transfer.isPending}>
        보내기
      </button>
    </form>
  );
}

function History({ accountNumber }: { accountNumber: string }) {
  const { data } = useSuspenseQuery(transactionsQuery(accountNumber));
  return (
    <section>
      <h2 className="mb-2 font-semibold">최근 거래</h2>
      {data.items.length === 0 ? (
        <p className="text-gray-600">거래가 없어요.</p>
      ) : (
        <ul className="divide-y rounded-xl bg-white shadow">
          {data.items.map((item) => (
            <li key={item.transactionId} className="flex justify-between p-3 text-sm">
              <span>
                {TYPE_LABEL[item.type]}
                <span className="ml-2 text-gray-400">{new Date(item.postedAt).toLocaleString("ko-KR")}</span>
              </span>
              <span className={OUTGOING.includes(item.type) ? "text-red-600" : "text-blue-600"}>
                {OUTGOING.includes(item.type) ? "-" : "+"}
                {formatWon(item.amount)}
              </span>
            </li>
          ))}
        </ul>
      )}
    </section>
  );
}
