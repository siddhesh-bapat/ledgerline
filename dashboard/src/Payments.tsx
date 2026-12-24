import { useState } from 'react';
import { money, post, short, STATES, time, usePoll, type Payment, type PaymentEvent, type PaymentState } from './api';
import { Action, Empty, Problem, State, stateLabel } from './ui';

export function Payments({ selected, select }: { selected?: string; select: (id: string) => void }) {
  const [filter, setFilter] = useState<PaymentState | ''>('');
  const { data, error } = usePoll<{ payments: Payment[] }>(`/api/payments?limit=50${filter && `&state=${filter}`}`, 1000);
  return (
    <div className="split">
      <section>
        <div className="heading">
          <h2>Latest payments</h2>
          <label className="inline">Show
            <select value={filter} onChange={(e) => setFilter(e.target.value as PaymentState | '')}>
              <option value="">all states</option>
              {STATES.map((s) => <option key={s} value={s}>{stateLabel(s)}</option>)}
            </select>
          </label>
        </div>
        <Problem text={error} />
        {data?.payments.length === 0 && <Empty>{filter ? 'No payments in this state.' : 'No payments yet. Send one from the left.'}</Empty>}
        {!!data?.payments.length && (
          <div className="scroll">
            <table>
              <thead><tr><th>Payment</th><th>Sent</th><th className="num">Amount</th><th>State</th><th className="num">Attempts</th></tr></thead>
              <tbody>
                {data.payments.map((p) => (
                  <tr key={p.id} className={p.id === selected ? 'selected' : ''}>
                    <td><button type="button" className="link" onClick={() => select(p.id)}>{short(p.id)}</button></td>
                    <td>{time(p.createdAt)}</td>
                    <td className="num">{money(p.amountMinor)}</td>
                    <td><State value={p.state} /></td>
                    <td className="num">{p.attemptCount}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </section>
      {selected && <Detail key={selected} id={selected} />}
    </div>
  );
}

function Detail({ id }: { id: string }) {
  const payment = usePoll<Payment>(`/api/payments/${id}`, 700);
  const history = usePoll<{ events: PaymentEvent[] }>(`/api/payments/${id}/history`, 700);
  const events = history.data?.events ?? [];
  const p = payment.data;
  return (
    <section className="detail">
      <h2>Payment {short(id)}</h2>
      <Problem text={payment.error} />
      {p && <p className="total">{money(p.amountMinor)} <State value={p.state} /></p>}
      <ol className="history">
        {events.map((e, i) => (
          <li key={i} className={e.newState}>
            <strong>{stateLabel(e.newState)}</strong>
            <span>{e.reason}</span>
            <small>{time(e.at)} by {e.actor}{i > 0 && `, ${gap(events[i - 1]!.at, e.at)} later`}</small>
          </li>
        ))}
      </ol>
      {p?.state === 'UNKNOWN' && <p className="hint">The bank has not given a clear answer. The money stays reserved while the workers keep asking.</p>}
      {p?.state === 'NEEDS_REVIEW' && <Review id={id} />}
      <p className="hint"><code>{id}</code></p>
    </section>
  );
}

function Review({ id }: { id: string }) {
  const [reason, setReason] = useState('');
  const resolve = (outcome: string) => async () => { await post(`/api/admin/payments/${id}/resolve`, { outcome, reason }); };
  return (
    <div className="review">
      <h3>Decide by hand</h3>
      <label>Reason<input value={reason} onChange={(e) => setReason(e.target.value)} placeholder="What did the bank tell you?" /></label>
      <div className="row">
        <Action disabled={!reason.trim()} run={resolve('SUCCEEDED')}>Mark succeeded</Action>
        <Action disabled={!reason.trim()} run={resolve('FAILED')}>Mark failed</Action>
      </div>
    </div>
  );
}

function gap(a: string, b: string) {
  const ms = Date.parse(b) - Date.parse(a);
  return ms < 1000 ? `${ms} ms` : `${(ms / 1000).toFixed(1)} s`;
}
