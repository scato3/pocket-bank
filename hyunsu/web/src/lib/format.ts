const won = new Intl.NumberFormat("ko-KR");

export function formatWon(amount: number) {
  return `${won.format(amount)}원`;
}

// 원 단위 정수만. 숫자가 아닌 글자는 지운다
export function parseWon(input: string): number | null {
  const digits = input.replace(/[^0-9]/g, "");
  if (!digits) {
    return null;
  }
  const amount = Number(digits);
  return Number.isSafeInteger(amount) && amount > 0 ? amount : null;
}
