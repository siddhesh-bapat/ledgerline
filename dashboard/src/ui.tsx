import { useState, type ReactNode } from 'react';
import { message, type PaymentState } from './api';

const LABELS: Record<PaymentState, string> = {
  PENDING: 'Pending', PROCESSING: 'Processing', SUCCEEDED: 'Succeeded', FAILED: 'Failed', UNKNOWN: 'Unknown',
  NEEDS_REVIEW: 'Needs review',
};
export const stateLabel = (s: PaymentState) => LABELS[s];

export const State = ({ value }: { value: PaymentState }) => <span className={`state ${value}`}>{LABELS[value]}</span>;

/** A button that runs an async action, blocks double clicks, and shows what happened next to itself. */
export function Action({ children, run, disabled, quiet }: {
  children: ReactNode; run: () => Promise<string | void>; disabled?: boolean; quiet?: boolean;
}) {
  const [busy, setBusy] = useState(false);
  const [result, setResult] = useState<{ text: string; bad: boolean }>();
  return (
    <span className="action">
      <button type="button" className={quiet ? 'quiet' : ''} disabled={disabled || busy} onClick={async () => {
        setBusy(true);
        setResult(undefined);
        try {
          const text = await run();
          if (text) setResult({ text, bad: false });
        } catch (e) {
          setResult({ text: message(e), bad: true });
        } finally {
          setBusy(false);
        }
      }}>{children}</button>
      {result && <span role="status" className={result.bad ? 'note bad' : 'note'}>{result.text}</span>}
    </span>
  );
}

export const Empty = ({ children }: { children: ReactNode }) => <p className="empty">{children}</p>;
export const Problem = ({ text }: { text?: string }) => (text ? <p role="alert" className="problem">{text}</p> : null);
