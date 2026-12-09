import { useEffect, useState } from "react";

/** `value`가 `delayMs` 동안 바뀌지 않으면 그 값을 돌려준다. 입력할 때마다 검색 API를 부르지 않기 위해 쓴다. */
export function useDebouncedValue<T>(value: T, delayMs: number): T {
  const [debounced, setDebounced] = useState(value);
  useEffect(() => {
    const timer = setTimeout(() => setDebounced(value), delayMs);
    return () => clearTimeout(timer);
  }, [value, delayMs]);
  return debounced;
}
