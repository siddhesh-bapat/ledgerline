import { useState } from 'react';
import { post, short, time, usePoll, type DeadLetter } from './api';
import { Action, Empty, Problem } from './ui';

export function DeadLetters({ open }: { open: (id: string) => void }) {
  const [status, setStatus] = useState('OPEN');
  const { data, error, reload } = usePoll<{ deadLetters: DeadLetter[] }>(`/api/admin/dead-letters?status=${status}`, 1500);
  return (
    <section>
      <div className="heading">
        <h2>Messages the workers gave up on</h2>
        <label className="inline">Show
          <select value={status} onChange={(e) => setStatus(e.target.value)}>
            <option value="OPEN">open</option>
            <option value="REPLAYED">replayed</option>
          </select>
        </label>
        <Action quiet run={async () => { await post('/api/admin/demo/poison-message'); return 'Sent. It should appear here shortly.'; }}>Send a broken message</Action>
      </div>
      <Problem text={error} />
      {data?.deadLetters.length === 0 && <Empty>{status === 'OPEN' ? 'No open dead letters.' : 'Nothing has been replayed.'}</Empty>}
      {!!data?.deadLetters.length && (
        <div className="scroll">
          <table>
            <thead><tr><th>No.</th><th>Time</th><th>Payment</th><th>Message</th><th>Error</th><th /></tr></thead>
            <tbody>
              {data.deadLetters.map((d) => (
                <tr key={d.id}>
                  <td>{d.id}</td>
                  <td>{time(d.createdAt)}</td>
                  <td>{d.paymentId ? <button type="button" className="link" onClick={() => open(d.paymentId!)}>{short(d.paymentId)}</button> : 'none'}</td>
                  <td><code>{d.payload.slice(0, 80)}</code></td>
                  <td>{d.error.slice(0, 160)}</td>
                  <td>{d.status === 'OPEN' && <Action quiet run={async () => { await post(`/api/admin/dead-letters/${d.id}/replay`); reload(); }}>Replay</Action>}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
      <p className="hint">Replaying is safe: the worker looks at the payment’s saved state first. A message that is still broken comes back as a new entry.</p>
    </section>
  );
}
