export const AUTH_REQUEST_TIMEOUT_MS = 15_000;
// Allows the account bridge's 15-second body deadline to return its structured error first.
export const RECOMMENDATION_REQUEST_TIMEOUT_MS = 18_000;

export class RequestTimeoutError extends Error {
  constructor(message: string) {
    super(message);
    this.name = "RequestTimeoutError";
  }
}

/** Bound both fetch and response-body reading without treating unmount as a timeout. */
export async function withRequestDeadline<T>(
  request: (signal: AbortSignal) => Promise<T>,
  parentSignal: AbortSignal,
  timeoutMs: number,
  timeoutMessage: string,
): Promise<T> {
  if (!Number.isFinite(timeoutMs) || timeoutMs <= 0) throw new RangeError("Request timeout must be positive");
  if (parentSignal.aborted) throw new DOMException("Request cancelled", "AbortError");
  const controller = new AbortController();
  let timer: ReturnType<typeof setTimeout> | undefined;
  let cancel: () => void = () => {};
  const cancellation = new Promise<never>((_, reject) => {
    cancel = () => {
      reject(new DOMException("Request cancelled", "AbortError"));
      controller.abort();
    };
    parentSignal.addEventListener("abort", cancel, { once: true });
    timer = setTimeout(() => {
      reject(new RequestTimeoutError(timeoutMessage));
      controller.abort();
    }, timeoutMs);
  });
  try {
    // Race explicitly as well as aborting fetch: even a non-cooperative transport
    // cannot leave the caller's busy state waiting indefinitely.
    return await Promise.race([
      cancellation,
      Promise.resolve().then(() => {
        if (controller.signal.aborted) throw new DOMException("Request cancelled", "AbortError");
        return request(controller.signal);
      }),
    ]);
  } finally {
    clearTimeout(timer);
    parentSignal.removeEventListener("abort", cancel);
  }
}
