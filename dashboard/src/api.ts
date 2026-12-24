import { useEffect, useRef, useState } from 'react';

export type PaymentState = 'PENDING' | 'PROCESSING' | 'SUCCEEDED' | 'FAILED' | 'UNKNOWN' | 'NEEDS_REVIEW';
export const STATES: PaymentState[] = ['PENDING', 'PROCESSING', 'UNKNOWN', 'NEEDS_REVIEW', 'SUCCEEDED', 'FAILED'];

export interface Account { id: string; label: string | null; balanceMinor: number; availableMinor: number }
export interface Payment {
  id: string; sourceAccountId: string; destinationAccountId: string; amountMinor: number;
  state: PaymentState; attemptCount: number; createdAt: string; updatedAt: string;
}
export interface PaymentEvent { oldState: PaymentState | null; newState: PaymentState; reason: string; actor: string; at: string }
export interface Check { name: string; description: string; violations: number }
export interface Run {
  id: number; status: string; trigger: string; graceSeconds: number; paymentsChecked: number | null;
  transfersChecked: number | null; mismatchCount: number | null; error: string | null; startedAt: string;
}
export interface Mismatch {
  id: number; kind: string; transferKey: string; ourState: string | null; ourAmountMinor: number | null;
  bankStatus: string | null; bankAmountMinor: number | null;
}
export interface DeadLetter { id: number; paymentId: string | null; payload: string; error: string; status: string; createdAt: string }
export interface CrashPoint { point: string; armed: boolean; lastCrashAt: string | null }

export class ApiError extends Error {
  constructor(readonly status: number, readonly code: string, message: string) {
    super(message);
  }
}

// Kept for this browser tab only. The client key never reaches the browser: nginx adds it.
const ADMIN_KEY = 'ledgerline.adminKey';
export const adminKey = {
  get: () => sessionStorage.getItem(ADMIN_KEY) ?? '',
  set: (key: string) => sessionStorage.setItem(ADMIN_KEY, key),
  clear: () => sessionStorage.removeItem(ADMIN_KEY),
};

interface Options { method?: string; body?: unknown; idempotencyKey?: string }

export async function call<T>(path: string, options: Options = {}): Promise<{ data: T; replayed: boolean }> {
  const headers: Record<string, string> = {};
  if (path.startsWith('/api/admin') || path.startsWith('/bank-admin')) headers.Authorization = `Bearer ${adminKey.get()}`;
  if (options.body !== undefined) headers['Content-Type'] = 'application/json';
  if (options.idempotencyKey) headers['Idempotency-Key'] = options.idempotencyKey;
  let response: Response;
  try {
    response = await fetch(path, {
      method: options.method ?? (options.body === undefined ? 'GET' : 'POST'),
      headers,
      body: options.body === undefined ? undefined : JSON.stringify(options.body),
    });
  } catch {
    throw new ApiError(0, 'UNREACHABLE', 'The server cannot be reached');
  }
  const text = await response.text();
  let json: unknown;
  try {
    json = text ? JSON.parse(text) : undefined;
  } catch {
    json = undefined;
  }
  if (!response.ok) {
    const p = (json ?? {}) as { code?: string; detail?: string; errors?: string[] };
    throw new ApiError(response.status, p.code ?? `HTTP_${response.status}`,
      p.errors?.join(', ') ?? p.detail ?? `The server answered with HTTP ${response.status}`);
  }
  return { data: json as T, replayed: response.headers.get('Idempotent-Replay') === 'true' };
}

export const get = async <T,>(path: string) => (await call<T>(path)).data;
export const post = async <T,>(path: string, body: unknown = {}, idempotencyKey?: string) =>
  (await call<T>(path, { method: 'POST', body, idempotencyKey })).data;

/** Reloads a resource every so often. Keeps the last good data on screen while the server is unreachable. */
export function usePoll<T>(path: string | null, everyMs: number): { data?: T; error?: string; reload: () => void } {
  const [state, setState] = useState<{ path?: string | null; data?: T; error?: string }>({});
  const [tick, setTick] = useState(0);
  const current = useRef(path);
  current.current = path;
  useEffect(() => {
    if (!path) return;
    let timer: number | undefined;
    let stopped = false;
    const load = async () => {
      try {
        const data = await get<T>(path);
        if (!stopped) setState({ path, data });
      } catch (e) {
        if (!stopped) setState((s) => ({ path, data: s.path === path ? s.data : undefined, error: message(e) }));
      }
      if (!stopped) timer = window.setTimeout(load, everyMs);
    };
    void load();
    return () => { stopped = true; window.clearTimeout(timer); };
  }, [path, everyMs, tick]);
  const fresh = state.path === path;
  return { data: fresh ? state.data : undefined, error: fresh ? state.error : undefined, reload: () => setTick((t) => t + 1) };
}

export const message = (e: unknown) => (e instanceof Error ? e.message : String(e));

export const money = (minor: number | null) =>
  minor === null ? '–' : (minor / 100).toLocaleString('en-US', { style: 'currency', currency: 'USD' });

/** "12.34" to 1234 without going through a fraction. Returns null if it is not a valid amount. */
export function toCents(text: string): number | null {
  const m = /^\s*(\d{1,9})(?:\.(\d{1,2}))?\s*$/.exec(text);
  if (!m) return null;
  const cents = Number(m[1]) * 100 + Number((m[2] ?? '').padEnd(2, '0'));
  return cents > 0 ? cents : null;
}

export const time = (iso: string) => new Date(iso).toLocaleTimeString([], { hour12: false });
export const short = (id: string) => id.slice(0, 8);
