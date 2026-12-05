export const PRIYA_ID = '00000000-0000-4000-8000-000000000101';
export const ARJUN_ID = '00000000-0000-4000-8000-000000000102';
export const ARJUN_FAILED_ORDER = '00000000-0000-4000-8000-000000000404';
export const PRIYA_DUPLICATE_ORDER = '00000000-0000-4000-8000-000000000402';
export const UNKNOWN_ID = '00000000-0000-4000-8000-000000009999';

export function serviceKey(): string {
  const key = process.env.SUPPORT_CORE_SERVICE_API_KEY;
  if (!key) {
    throw new Error('SUPPORT_CORE_SERVICE_API_KEY is not set');
  }
  return key;
}

export function coreUrl(): string {
  return process.env.SUPPORT_CORE_URL ?? 'http://127.0.0.1:8080';
}
