import { queryOptions, useMutation, useQueryClient } from "@tanstack/react-query";
import { get, post } from "@/lib/api/client";
import type { Account, TransactionResult, Transactions } from "@/lib/api/types";

export const accountKeys = {
  all: ["accounts"] as const,
  transactions: (accountNumber: string) => ["accounts", accountNumber, "transactions"] as const,
};

export const accountsQuery = queryOptions({
  queryKey: accountKeys.all,
  queryFn: async () => (await get<{ accounts: Account[] }>("/accounts")).accounts,
});

export const transactionsQuery = (accountNumber: string) =>
  queryOptions({
    queryKey: accountKeys.transactions(accountNumber),
    queryFn: () => get<Transactions>(`/accounts/${accountNumber}/transactions`, { size: 20 }),
  });

// 돈이 움직인 뒤 잔액·내역은 서버 값으로 다시 읽는다. 화면에서 계산하지 않는다
function useInvalidateAccounts() {
  const queryClient = useQueryClient();
  return () => queryClient.invalidateQueries({ queryKey: accountKeys.all });
}

export function useOpenAccount() {
  const invalidate = useInvalidateAccounts();
  return useMutation({
    mutationFn: ({ ownerName, key }: { ownerName: string; key: string }) =>
      post<Account>("/accounts", { ownerName }, key),
    onSuccess: invalidate,
  });
}

export function useDeposit(accountNumber: string) {
  const invalidate = useInvalidateAccounts();
  return useMutation({
    mutationFn: ({ amount, key }: { amount: number; key: string }) =>
      post<TransactionResult>(`/accounts/${accountNumber}/deposits`, { amount }, key),
    onSuccess: invalidate,
  });
}

export function useTransfer(accountNumber: string) {
  const invalidate = useInvalidateAccounts();
  return useMutation({
    mutationFn: ({ toAccountNumber, amount, key }: { toAccountNumber: string; amount: number; key: string }) =>
      post<TransactionResult>(`/accounts/${accountNumber}/transfers`, { toAccountNumber, amount }, key),
    onSuccess: invalidate,
  });
}
