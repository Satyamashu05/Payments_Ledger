import { useEffect, useState } from 'react';
import type { AdminApi, LedgerTransaction, Tenant } from '../api';
import { errorText, rupees, shortTime, useInterval } from '../format';

type Props = { api: AdminApi; live: boolean };

// The ledger: newest transactions first, each with the entries that make it up and the app
// version that wrote it. A transaction whose entries do not sum to zero is flagged.
export function LedgerView({ api, live }: Props) {
  const [tenants, setTenants] = useState<Tenant[]>([]);
  const [tenantId, setTenantId] = useState<number>(0);
  const [rows, setRows] = useState<LedgerTransaction[]>([]);
  const [older, setOlder] = useState<LedgerTransaction[]>([]);
  const [error, setError] = useState('');

  useEffect(() => {
    api.tenants().then(setTenants).catch((e) => setError(errorText(e)));
  }, [api]);

  useEffect(() => setOlder([]), [tenantId]);

  useInterval(() => {
    api.transactions(tenantId || undefined)
      .then((t) => {
        setRows(t);
        setError('');
      })
      .catch((e) => setError(errorText(e)));
  }, 3000, live);

  const all = [...rows, ...older.filter((o) => !rows.some((r) => r.id === o.id))];
  const tenantName = (id: number) => tenants.find((t) => t.id === id)?.name ?? `#${id}`;
  // A broken transaction stays in the ledger forever; once a correction offsets it, say so.
  const correctedBy = new Map(all.filter((t) => t.correctsTransactionId).map((t) => [t.correctsTransactionId, t.id]));

  function loadOlder() {
    const oldest = all[all.length - 1];
    if (!oldest) return;
    api.transactions(tenantId || undefined, oldest.id)
      .then((t) => setOlder((current) => [...current, ...t]))
      .catch((e) => setError(errorText(e)));
  }

  return (
    <section>
      <h2>Ledger entries</h2>
      <label>
        Tenant{' '}
        <select value={tenantId} onChange={(e) => setTenantId(Number(e.target.value))}>
          <option value={0}>All tenants</option>
          {tenants.map((t) => (
            <option key={t.id} value={t.id}>{t.name}</option>
          ))}
        </select>
      </label>
      {error && <p className="error">{error}</p>}
      <table>
        <thead>
          <tr>
            <th>#</th>
            <th>Time</th>
            <th>Tenant</th>
            <th>Kind</th>
            <th className="num">Amount</th>
            <th className="num">Fee</th>
            <th>Entries (account: amount)</th>
            <th>Version</th>
          </tr>
        </thead>
        <tbody>
          {all.map((t) => {
            const sum = t.entries.reduce((s, e) => s + e.amountPaise, 0);
            const broken = sum !== 0 && t.kind !== 'ADJUSTMENT' && !correctedBy.has(t.id);
            return (
              <tr key={t.id} className={broken ? 'broken' : ''}>
                <td>{t.id}</td>
                <td>{shortTime(t.createdAt)}</td>
                <td>{tenantName(t.tenantId)}</td>
                <td>
                  <span className={`badge ${t.kind.toLowerCase()}`}>{t.kind}</span>
                  {t.correctsTransactionId && <span className="muted"> corrects #{t.correctsTransactionId}</span>}
                </td>
                <td className="num">{rupees(t.amountPaise)}</td>
                <td className="num">{rupees(t.feePaise)}</td>
                <td className="entries">
                  {t.entries.map((e, i) => (
                    <span key={i} className={e.amountPaise < 0 ? 'debit' : 'credit'}>
                      #{e.accountId} {e.accountKind.toLowerCase()}: {e.amountPaise > 0 ? '+' : ''}{rupees(e.amountPaise)}
                    </span>
                  ))}
                  {sum !== 0 && t.kind !== 'ADJUSTMENT' && (
                    <span className={broken ? 'negative' : 'muted'}>
                      {' '}sum {rupees(sum)}{correctedBy.has(t.id) && `, corrected by #${correctedBy.get(t.id)}`}
                    </span>
                  )}
                </td>
                <td><code>{t.appVersion}</code></td>
              </tr>
            );
          })}
        </tbody>
      </table>
      <button onClick={loadOlder} disabled={all.length === 0}>Load older</button>
    </section>
  );
}
