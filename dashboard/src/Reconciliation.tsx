import { useState } from 'react';
import { call, money, post, short, time, usePoll, type Mismatch, type Run } from './api';
import { Action, Empty, Problem } from './ui';

const KINDS: Record<string, string> = {
  ONLY_IN_LEDGER: 'In our ledger, not at the bank',
  ONLY_AT_BANK: 'At the bank, not in our ledger',
  DIFFERENT_AMOUNT: 'Different amounts',
  DIFFERENT_OUTCOME: 'Different outcomes',
};

export function Reconciliation({ open }: { open: (id: string) => void }) {
  const [kind, setKind] = useState('DIFFERENT_AMOUNT');
  const runs = usePoll<{ runs: Run[] }>('/api/admin/reconciliation-runs', 3000);
  const found = usePoll<{ run: Run | null; mismatches: Mismatch[] }>('/api/admin/mismatches', 3000);
  const run = found.data?.run;
  return (
    <section>
      <div className="heading">
        <h2>Our ledger against the bank</h2>
        <Action run={async () => {
          const r = await post<Run>('/api/admin/reconciliation-runs?graceSeconds=0');
          runs.reload();
          found.reload();
          return r.status === 'COMPLETED' ? `Compared ${r.paymentsChecked} payments with ${r.transfersChecked} transfers` : `Run failed: ${r.error}`;
        }}>Compare now</Action>
      </div>
      <div className="row plant">
        <label>Tamper with the bank’s records
          <select value={kind} onChange={(e) => setKind(e.target.value)}>
            {Object.entries(KINDS).map(([k, v]) => <option key={k} value={k}>{v}</option>)}
          </select>
        </label>
        <Action quiet run={async () => {
          const { data } = await call<{ key: string }>('/bank-admin/mismatches', { body: { kind } });
          return `Changed ${data.key.startsWith('planted') ? 'an invented transfer' : short(data.key)}. Now compare.`;
        }}>Plant mismatch</Action>
      </div>
      <Problem text={runs.error ?? found.error} />
      {run && found.data?.mismatches.length === 0 && <Empty>Run {run.id} at {time(run.startedAt)} found no differences.</Empty>}
      {found.data && !run && <Empty>No run yet. A scheduled run happens every five minutes.</Empty>}
      {!!found.data?.mismatches.length && (
        <div className="scroll">
          <table>
            <thead><tr><th>Difference</th><th>Payment</th><th>Ours</th><th>Bank</th></tr></thead>
            <tbody>
              {found.data.mismatches.map((m) => (
                <tr key={m.id}>
                  <td>{KINDS[m.kind] ?? m.kind}</td>
                  <td>{m.ourState ? <button type="button" className="link" onClick={() => open(m.transferKey)}>{short(m.transferKey)}</button> : m.transferKey.slice(0, 16)}</td>
                  <td>{m.ourState ? `${money(m.ourAmountMinor)} ${m.ourState.toLowerCase()}` : 'no record'}</td>
                  <td>{m.bankStatus ? `${money(m.bankAmountMinor)} ${m.bankStatus.toLowerCase()}` : 'no record'}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
      <p className="hint">Differences are reported, never repaired automatically.</p>
      <h3>Runs</h3>
      <div className="scroll">
        <table>
          <thead><tr><th>Run</th><th>Started</th><th>By</th><th>Status</th><th className="num">Payments</th><th className="num">Transfers</th><th className="num">Differences</th></tr></thead>
          <tbody>
            {runs.data?.runs.map((r) => (
              <tr key={r.id}>
                <td>{r.id}</td><td>{time(r.startedAt)}</td><td>{r.trigger}</td><td>{r.status.toLowerCase()}</td>
                <td className="num">{r.paymentsChecked ?? '–'}</td><td className="num">{r.transfersChecked ?? '–'}</td><td className="num">{r.mismatchCount ?? '–'}</td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>
    </section>
  );
}
