import { useState } from 'react';
import { ApiError, call, money, post, short, toCents, usePoll, type Account, type CrashPoint, type Payment } from './api';
import { Action, Problem } from './ui';

const CRASHES: Record<string, string> = {
  'worker.after-bank-call': 'Worker, after the bank moved the money',
  'worker.after-claim-commit': 'Worker, just before calling the bank',
  'worker.before-claim-commit': 'Worker, before claiming the payment',
  'worker.before-result-commit': 'Worker, while saving the result',
  'worker.after-result-commit': 'Worker, after saving, before telling Kafka',
  'publisher.before-send': 'Publisher, before sending to Kafka',
  'publisher.after-send': 'Publisher, after sending, before noting it',
  'publisher.after-commit': 'Publisher, after noting it',
  'api.before-commit': 'API, before accepting the payment',
  'api.after-commit': 'API, after accepting, before replying',
};
const FAULTS: [string, string][] = [
  ['TIMEOUT_AFTER_APPLY', 'Moves the money, then the reply is lost'],
  ['TIMEOUT_APPLIED_LATE', 'Hangs, then moves the money late'],
  ['TIMEOUT_NEVER_APPLIED', 'Hangs and never moves the money'],
  ['ERROR_AFTER_APPLY', 'Moves the money, then returns an error'],
  ['ERROR_BEFORE_APPLY', 'Returns an error, no money moved'],
  ['DUPLICATE_DELIVERY', 'Receives the request twice'],
  ['DECLINE', 'Declines the payment'],
];
const HEALTHY = { seed: 1, latencyMinMs: 20, latencyMaxMs: 80, hangMs: 4000, lookupErrorRate: 0, rates: {} };

interface Sent { body: object; key: string; id: string }

export function Controls({ onSent }: { onSent: (id: string) => void }) {
  const accounts = usePoll<{ accounts: Account[] }>('/api/accounts', 2000);
  const crashes = usePoll<{ crashPoints: CrashPoint[] }>('/api/admin/demo/crash-points', 1000);
  const [from, setFrom] = useState('');
  const [to, setTo] = useState('');
  const [amount, setAmount] = useState('25.00');
  const [sent, setSent] = useState<Sent>();
  const [crash, setCrash] = useState(Object.keys(CRASHES)[0]!);
  const [fault, setFault] = useState(FAULTS[0]![0]);

  const list = accounts.data?.accounts ?? [];
  const source = from || list[0]?.id || '';
  const target = to || list.find((a) => a.id !== source)?.id || '';
  const cents = toCents(amount);
  const armed = crashes.data?.crashPoints.filter((c) => c.armed) ?? [];

  const createAccounts = async () => {
    for (const label of ['Alpha', 'Beta']) {
      const { id } = await post<Account>('/api/accounts', { label, currency: 'USD' });
      await post(`/api/accounts/${id}/fund`, { amountMinor: 100_000, currency: 'USD' }, crypto.randomUUID());
    }
    accounts.reload();
  };
  const request = () => ({ sourceAccountId: source, destinationAccountId: target, amountMinor: cents, currency: 'USD' });

  /** Sends until there is an answer. Repeating is safe only because the key stays the same. */
  const send = async () => {
    const body = request();
    const key = crypto.randomUUID();
    for (let attempt = 1; ; attempt++) {
      try {
        const { data, replayed } = await call<Payment>('/api/payments', { body, idempotencyKey: key });
        setSent({ body, key, id: data.id });
        onSent(data.id);
        accounts.reload();
        return attempt === 1 ? 'Accepted'
          : `Accepted on attempt ${attempt}. ${replayed ? 'The first attempt had been saved, so no second payment was made.' : 'The first attempt had not been saved.'}`;
      } catch (e) {
        const mayHaveArrived = e instanceof ApiError && (e.status === 0 || e.status >= 500);
        if (!mayHaveArrived || attempt >= 40) throw e;
        await new Promise((r) => setTimeout(r, 1000));
      }
    }
  };

  const burst = async () => {
    const results = await Promise.allSettled(Array.from({ length: 80 }, () =>
      post('/api/payments', { ...request(), amountMinor: 1 }, crypto.randomUUID())));
    const refused = results.filter((r) => r.status === 'rejected' && (r.reason as ApiError).status === 429).length;
    const ok = results.filter((r) => r.status === 'fulfilled').length;
    accounts.reload();
    return `${ok} accepted, ${refused} refused by the rate limit${ok + refused < 80 ? `, ${80 - ok - refused} failed` : ''}`;
  };

  return (
    <aside>
      <section>
        <h2>Send a payment</h2>
        <Problem text={accounts.error} />
        {list.length < 2 ? (
          <>
            <p className="hint">Start with two accounts holding $1,000 each.</p>
            <Action run={createAccounts}>Create demo accounts</Action>
          </>
        ) : (
          <>
            <AccountSelect label="From" accounts={list} value={source} onChange={setFrom} />
            <AccountSelect label="To" accounts={list.filter((a) => a.id !== source)} value={target} onChange={setTo} />
            <label>Amount in dollars
              <input inputMode="decimal" value={amount} onChange={(e) => setAmount(e.target.value)} aria-invalid={cents === null} />
            </label>
            {cents === null && <p className="problem">Enter an amount such as 25 or 25.50</p>}
            <div className="row"><Action run={send} disabled={cents === null}>Send {cents === null ? '' : money(cents)}</Action></div>
            <div className="row">
              <Action quiet disabled={!sent} run={async () => {
                const { data, replayed } = await call<Payment>('/api/payments', { body: sent!.body, idempotencyKey: sent!.key });
                return replayed && data.id === sent!.id ? `Same answer as before, no new payment (${short(data.id)})` : `New payment ${short(data.id)}`;
              }}>Send the same request again</Action>
            </div>
            <div className="row"><Action quiet run={burst}>Send 80 at once</Action></div>
          </>
        )}
      </section>

      <section>
        <h2>Crash a process</h2>
        <label>The next payment kills the
          <select value={crash} onChange={(e) => setCrash(e.target.value)}>
            {Object.entries(CRASHES).map(([k, v]) => <option key={k} value={k}>{v}</option>)}
          </select>
        </label>
        <Action run={async () => { await post('/api/admin/demo/crash-points', { point: crash }); crashes.reload(); }}>Arm crash</Action>
        {armed.map((c) => <p key={c.point} className="armed">Armed: {CRASHES[c.point] ?? c.point}</p>)}
        <p className="hint">The process is killed outright, then Docker restarts it. Recovery takes 10 to 20 seconds.</p>
      </section>

      <section>
        <h2>Break the bank</h2>
        <label>On the next transfer, the bank
          <select value={fault} onChange={(e) => setFault(e.target.value)}>
            {FAULTS.map(([k, v]) => <option key={k} value={k}>{v}</option>)}
          </select>
        </label>
        <Action run={async () => { await post('/bank-admin/faults/next', { fault }); return 'Set for the next transfer'; }}>Set fault</Action>
        <div className="row">
          <Action quiet run={async () => {
            await call('/bank-admin/faults', { method: 'PUT', body: { ...HEALTHY, lookupErrorRate: 1, rates: { ERROR_BEFORE_APPLY: 1 } } });
            return 'The bank now fails every request';
          }}>Take bank down</Action>
          <Action quiet run={async () => {
            await call('/bank-admin/faults', { method: 'PUT', body: HEALTHY });
            return 'The bank works normally';
          }}>Restore bank</Action>
        </div>
      </section>
    </aside>
  );
}

function AccountSelect({ label, accounts, value, onChange }: {
  label: string; accounts: Account[]; value: string; onChange: (id: string) => void;
}) {
  return (
    <label>{label}
      <select value={value} onChange={(e) => onChange(e.target.value)}>
        {accounts.map((a) => (
          <option key={a.id} value={a.id}>
            {a.label ?? 'Account'} {short(a.id)}: {money(a.availableMinor)}{a.availableMinor !== a.balanceMinor ? ` (${money(a.balanceMinor - a.availableMinor)} reserved)` : ''}
          </option>
        ))}
      </select>
    </label>
  );
}
