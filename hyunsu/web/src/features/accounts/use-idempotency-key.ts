import { useState } from "react";
import { isSettled } from "./idempotency";

// 제출 한 번에 키 하나. 결과를 모르면(uncertain) 키와 입력을 그대로 묶어 두고 같은 내용으로만 다시 보내게 한다
export function useIdempotencyKey() {
  const [key, setKey] = useState(() => crypto.randomUUID());
  const [uncertain, setUncertain] = useState(false);
  const renew = () => {
    setKey(crypto.randomUUID());
    setUncertain(false);
  };
  const settle = (error: unknown) => {
    if (isSettled(error)) {
      renew();
    } else {
      setUncertain(true);
    }
  };
  return { key, uncertain, settle, renew };
}
