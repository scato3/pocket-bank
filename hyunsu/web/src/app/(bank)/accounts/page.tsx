"use client";

import { useSuspenseQuery } from "@tanstack/react-query";
import Link from "next/link";
import { Suspense, useState } from "react";
import { toast } from "sonner";
import { accountsQuery, useOpenAccount } from "@/features/accounts/api";
import { useIdempotencyKey } from "@/features/accounts/use-idempotency-key";
import { formatWon } from "@/lib/format";

export default function AccountsPage() {
  return (
    <>
      <OpenAccountForm />
      <Suspense fallback={<p>불러오는 중…</p>}>
        <AccountList />
      </Suspense>
    </>
  );
}

function AccountList() {
  const { data: accounts } = useSuspenseQuery(accountsQuery);
  if (accounts.length === 0) {
    return <p className="text-gray-600">계좌가 없어요. 먼저 계좌를 열어 주세요.</p>;
  }
  return (
    <ul className="flex flex-col gap-3">
      {accounts.map((account) => (
        <li key={account.accountNumber}>
          <Link
            href={`/accounts/${account.accountNumber}`}
            className="flex justify-between rounded-xl bg-white p-4 shadow"
          >
            <span>
              <span className="block font-medium">{account.ownerName}</span>
              <span className="text-sm text-gray-500">{account.accountNumber}</span>
            </span>
            <span className="font-semibold">{formatWon(account.balance)}</span>
          </Link>
        </li>
      ))}
    </ul>
  );
}

function OpenAccountForm() {
  const [ownerName, setOwnerName] = useState("");
  const { key, uncertain, settle } = useIdempotencyKey();
  const open = useOpenAccount();
  return (
    <form
      className="mb-6 flex gap-2"
      onSubmit={(event) => {
        event.preventDefault();
        open.mutate(
          { ownerName, key },
          {
            onSuccess: () => {
              toast.success("계좌를 열었어요");
              setOwnerName("");
            },
            onSettled: (_data, error) => settle(error),
          },
        );
      }}
    >
      <input
        className="flex-1 rounded-lg border px-3 py-2 read-only:bg-gray-100"
        placeholder="예금주 이름"
        value={ownerName}
        readOnly={uncertain}
        onChange={(event) => setOwnerName(event.target.value)}
      />
      <button className="rounded-lg bg-blue-600 px-4 text-white disabled:opacity-50" disabled={open.isPending}>
        계좌 열기
      </button>
    </form>
  );
}
