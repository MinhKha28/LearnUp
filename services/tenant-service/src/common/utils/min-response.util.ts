export const MIN_RESPONSE_ENV = 'REGISTRATION_MIN_RESPONSE_MS';
export const DEFAULT_MIN_RESPONSE_MS = 500;

/**
 * BR-12: UC02 và UC03.1 không được để lộ email đã có tài khoản qua thời gian phản hồi. Đọc ngưỡng tối thiểu
 * (mili giây) từ cấu hình: để trống thì dùng mặc định, 0 là tắt, giá trị khác số nguyên không âm thì báo lỗi.
 */
export function parseMinResponseMs(value: unknown): number {
  if (value === undefined || value === null || value === '') {
    return DEFAULT_MIN_RESPONSE_MS;
  }
  const text = typeof value === 'number' ? String(value) : value;
  if (typeof text !== 'string' || !/^\d+$/.test(text.trim())) {
    throw new Error(
      `${MIN_RESPONSE_ENV} must be a whole number of milliseconds, 0 or more.`,
    );
  }
  return Number(text.trim());
}

/** Kiểm khi khởi động, để cấu hình sai làm tenant dừng ngay thay vì lỗi ở lượt đăng ký đầu tiên. */
export function validateMinResponseEnvironment(
  config: Record<string, unknown>,
): Record<string, unknown> {
  parseMinResponseMs(config[MIN_RESPONSE_ENV]);
  return config;
}

/** Đồng hồ đơn điệu: đo khoảng thời gian không bị lệch khi giờ hệ thống thay đổi. */
export const monotonicNowMs = (): number => performance.now();

export const sleepMs = (ms: number): Promise<void> =>
  new Promise((resolve) => setTimeout(resolve, ms));

/** Chờ thêm phần còn thiếu để tính từ `startedAtMs` đã trôi qua ít nhất `minMs`; đủ rồi thì không chờ. */
export async function waitUntilElapsed(
  startedAtMs: number,
  minMs: number,
  now: () => number = monotonicNowMs,
  sleep: (ms: number) => Promise<void> = sleepMs,
): Promise<void> {
  const remaining = minMs - (now() - startedAtMs);
  if (remaining > 0) await sleep(remaining);
}
