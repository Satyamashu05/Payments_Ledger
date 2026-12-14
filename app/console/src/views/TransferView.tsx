import { useEffect, useState } from 'react';
import type { AdminApi, Tenant, TenantCallResult } from '../api';
import { tenantCall } from '../api';
import { errorText } from '../format';

type Props = { api: AdminApi };
type Operation = 'transfer' | 'topup' | 'wallet';

const newKey = () => crypto.randomUUID();
const savedKey = (slug: string) => sessionStorage.getItem(`tenant-key:${slug}`) ?? '';

// Moves money as a tenant would: with the tenant's own API key (from "make keys"), never the
// admin token. "Send again (same key)" repeats the exact request with the same Idempotency-Key,
// to show that a retry is answered from the ledger and moves no money twice.
export function TransferView({ api }: Props) {
  const [tenants, setTenants] = useState<Tenant[]>([]);
  const [slug, setSlug] = useState('quickmart');
  const [apiKey, setApiKey] = useState(savedKey('quickmart'));
  const [operation, setOperation] = useState<Operation>('transfer');
  const [from, setFrom] = useState('');
  const [to, setTo] = useState('');
  const [rupeesInput, setRupeesInput] = useState('200');
  const [externalRef, setExternalRef] = useState('cust-1001');
  const [idempotencyKey, setIdempotencyKey] = useState(newKey());
  const [results, setResults] = useState<TenantCallResult[]>([]);
  const [error, setError] = useState('');

  useEffect(() => {
    api.tenants().then(setTenants).catch((e) => setError(errorText(e)));
  }, [api]);

  function chooseTenant(next: string) {
    setSlug(next);
    setApiKey(savedKey(next));
  }

  function rememberKey(value: string) {
    setApiKey(value);
    sessionStorage.setItem(`tenant-key:${slug}`, value);
  }

  async function send(sameKey: boolean) {
    setError('');
    const key = sameKey ? idempotencyKey : newKey();
    if (!sameKey) setIdempotencyKey(key);
    const amountPaise = Math.round(Number(rupeesInput) * 100);
    try {
      let result: TenantCallResult;
      if (operation === 'wallet') {
        result = await tenantCall(apiKey, '/v1/wallets', { externalRef });
      } else if (operation === 'topup') {
        result = await tenantCall(apiKey, '/v1/topups', { walletId: Number(to), amountPaise }, key);
      } else {
        result = await tenantCall(apiKey, '/v1/transfers',
          { fromWalletId: Number(from), toWalletId: Number(to), amountPaise }, key);
      }
      setResults((current) => [result, ...current].slice(0, 8));
    } catch (e) {
      setError(errorText(e));
    }
  }

  return (
    <section>
      <h2>Make a transfer (as a tenant)</h2>
      <div className="form">
        <label>
          Tenant
          <select value={slug} onChange={(e) => chooseTenant(e.target.value)}>
            {tenants.map((t) => <option key={t.id} value={t.slug}>{t.name}</option>)}
          </select>
        </label>
        <label className="wide">
          Tenant API key <span className="muted">(make keys)</span>
          <input type="password" value={apiKey} onChange={(e) => rememberKey(e.target.value)} placeholder="plk_..." />
        </label>
        <label>
          Operation
          <select value={operation} onChange={(e) => setOperation(e.target.value as Operation)}>
            <option value="transfer">Transfer between wallets</option>
            <option value="topup">Top up a wallet</option>
            <option value="wallet">Create a wallet</option>
          </select>
        </label>
        {operation === 'transfer' && (
          <label>From wallet # <input value={from} onChange={(e) => setFrom(e.target.value)} inputMode="numeric" /></label>
        )}
        {operation !== 'wallet' && (
          <>
            <label>{operation === 'topup' ? 'Wallet #' : 'To wallet #'} <input value={to} onChange={(e) => setTo(e.target.value)} inputMode="numeric" /></label>
            <label>Amount (₹) <input value={rupeesInput} onChange={(e) => setRupeesInput(e.target.value)} inputMode="decimal" /></label>
          </>
        )}
        {operation === 'wallet' && (
          <label>Customer reference <input value={externalRef} onChange={(e) => setExternalRef(e.target.value)} /></label>
        )}
      </div>
      {operation !== 'wallet' && <p className="muted">Idempotency-Key: <code>{idempotencyKey}</code></p>}
      <div className="buttons">
        <button className="primary" onClick={() => send(false)} disabled={!apiKey}>Send (new key)</button>
        {operation !== 'wallet' && (
          <button onClick={() => send(true)} disabled={!apiKey}>Send again (same key)</button>
        )}
      </div>
      {error && <p className="error">{error}</p>}
      {results.map((r, i) => (
        <div key={i} className={`result status-${Math.floor(r.status / 100)}xx`}>
          <div>
            <strong>{r.status}</strong> {r.request} <span className="muted">at {r.at}</span>
            {r.replayed === 'true' && <span className="badge replay">Idempotent replay: no money moved</span>}
            {r.retryAfter && <span className="badge limited">Rate limited: retry after {r.retryAfter} s</span>}
          </div>
          <pre>{JSON.stringify(r.body, null, 2)}</pre>
        </div>
      ))}
    </section>
  );
}
