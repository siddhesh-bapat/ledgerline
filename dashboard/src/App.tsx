import { useState } from 'react';
import { adminKey, get, message, usePoll, type Check } from './api';
import { Controls } from './Controls';
import { DeadLetters } from './DeadLetters';
import { Payments } from './Payments';
import { Reconciliation } from './Reconciliation';
import { Problem } from './ui';

const TABS = ['Payments', 'Reconciliation', 'Dead letters'] as const;

export function App() {
  const [signedIn, setSignedIn] = useState(adminKey.get() !== '');
  if (!signedIn) return <SignIn done={() => setSignedIn(true)} />;
  return <Main signOut={() => { adminKey.clear(); setSignedIn(false); }} />;
}

function Main({ signOut }: { signOut: () => void }) {
  const [tab, setTab] = useState<(typeof TABS)[number]>('Payments');
  const [selected, setSelected] = useState<string>();
  const open = (id: string) => { setSelected(id); setTab('Payments'); };
  return (
    <>
      <header>
        <h1>Ledgerline</h1>
        <Books />
        <nav>
          <a href="http://localhost:3000/d/ledgerline" target="_blank" rel="noreferrer">Grafana</a>
          <button type="button" className="quiet" onClick={signOut}>Forget admin key</button>
        </nav>
      </header>
      <div className="layout">
        <Controls onSent={open} />
        <main>
          <div className="tabs" role="tablist">
            {TABS.map((t) => (
              <button key={t} type="button" role="tab" aria-selected={t === tab} onClick={() => setTab(t)}>{t}</button>
            ))}
          </div>
          {tab === 'Payments' && <Payments selected={selected} select={setSelected} />}
          {tab === 'Reconciliation' && <Reconciliation open={open} />}
          {tab === 'Dead letters' && <DeadLetters open={open} />}
        </main>
      </div>
    </>
  );
}

/** The point of the whole project, always visible: are the books correct right now? */
function Books() {
  const { data, error } = usePoll<{ ok: boolean; checks: Check[] }>('/api/admin/invariants', 2000);
  const broken = data?.checks.filter((c) => c.violations > 0) ?? [];
  const status = error ? 'API not reachable' : !data ? 'Checking the books' : data.ok ? 'Books are correct' : 'Books are broken';
  return (
    <details className={`books ${error || !data ? 'unsure' : data.ok ? 'good' : 'broken'}`}>
      <summary>{status}{data && !error && <small>{data.checks.length - broken.length} of {data.checks.length} checks pass</small>}</summary>
      {data && (
        <ul>{data.checks.map((c) => <li key={c.name} className={c.violations === 0 ? '' : 'bad'}>{c.violations === 0 ? '✓' : `✗ ${c.violations}×`} {c.description}</li>)}</ul>
      )}
    </details>
  );
}

function SignIn({ done }: { done: () => void }) {
  const [key, setKey] = useState('');
  const [error, setError] = useState<string>();
  return (
    <form className="signin" onSubmit={async (e) => {
      e.preventDefault();
      adminKey.set(key.trim());
      try {
        await get('/api/admin/invariants');
        done();
      } catch (problem) {
        adminKey.clear();
        setError(message(problem));
      }
    }}>
      <h1>Ledgerline</h1>
      <p>A payment pipeline that keeps its books correct when parts of it crash. All money is fake.</p>
      <label htmlFor="key">Admin key</label>
      <input id="key" type="password" autoComplete="off" value={key} onChange={(e) => setKey(e.target.value)} />
      <p className="hint">It is <code>ADMIN_API_KEY</code> in your <code>.env</code> file.</p>
      <Problem text={error} />
      <button type="submit" disabled={!key.trim()}>Open dashboard</button>
    </form>
  );
}
