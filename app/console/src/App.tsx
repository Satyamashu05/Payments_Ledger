import { useEffect, useMemo, useState } from 'react';
import { adminApi, fetchVersion } from './api';
import { TenantsView } from './views/TenantsView';
import { WalletsView } from './views/WalletsView';
import { LedgerView } from './views/LedgerView';
import { TransferView } from './views/TransferView';
import { ViolationsView } from './views/ViolationsView';

const TABS = [
  { id: 'tenants', label: 'Tenants & usage' },
  { id: 'wallets', label: 'Wallets & balances' },
  { id: 'ledger', label: 'Ledger entries' },
  { id: 'transfer', label: 'Transfer' },
  { id: 'violations', label: 'Violations' },
] as const;

type TabId = (typeof TABS)[number]['id'];

export function App() {
  // The operator's ADMIN_TOKEN ("make keys"), kept only for this browser tab.
  const [token, setToken] = useState(() => sessionStorage.getItem('admin-token') ?? '');
  const [draft, setDraft] = useState('');
  const [tab, setTab] = useState<TabId>(() => (location.hash.slice(1) as TabId) || 'tenants');
  const [live, setLive] = useState(true);
  const api = useMemo(() => adminApi(token), [token]);

  useEffect(() => {
    location.hash = tab;
  }, [tab]);

  function signIn(event: React.FormEvent) {
    event.preventDefault();
    sessionStorage.setItem('admin-token', draft.trim());
    setToken(draft.trim());
  }

  function signOut() {
    sessionStorage.removeItem('admin-token');
    setToken('');
  }

  return (
    <div className="page">
      <header>
        <h1>Payments Ledger <span className="muted">ops console</span></h1>
        {token && (
          <div className="header-actions">
            <label className="toggle">
              <input type="checkbox" checked={live} onChange={(e) => setLive(e.target.checked)} /> live refresh
            </label>
            <button onClick={signOut}>Sign out</button>
          </div>
        )}
      </header>

      {!token ? (
        <form className="signin" onSubmit={signIn}>
          <h2>Operator sign-in</h2>
          <p className="muted">Paste the ADMIN_TOKEN printed by <code>make keys</code>.</p>
          <input type="password" value={draft} onChange={(e) => setDraft(e.target.value)} placeholder="ADMIN_TOKEN" autoFocus />
          <button className="primary" type="submit" disabled={!draft.trim()}>Sign in</button>
        </form>
      ) : (
        <>
          <nav>
            {TABS.map((t) => (
              <button key={t.id} className={t.id === tab ? 'active' : ''} onClick={() => setTab(t.id)}>
                {t.label}
              </button>
            ))}
          </nav>
          <main>
            {tab === 'tenants' && <TenantsView api={api} live={live} />}
            {tab === 'wallets' && <WalletsView api={api} live={live} />}
            {tab === 'ledger' && <LedgerView api={api} live={live} />}
            {tab === 'transfer' && <TransferView api={api} />}
            {tab === 'violations' && <ViolationsView api={api} live={live} />}
          </main>
        </>
      )}

      <Footer />
    </div>
  );
}

// The version and commit of the API serving this page: push a change, refresh, see the new commit.
function Footer() {
  const [info, setInfo] = useState({ version: '…', commit: '…' });

  useEffect(() => {
    fetchVersion().then(setInfo).catch(() => setInfo({ version: '?', commit: '?' }));
  }, []);

  return (
    <footer>
      Payments Ledger · auto-deployed by Jenkins · version <span id="version">{info.version}</span> · commit{' '}
      <span id="commit">{info.commit}</span>
    </footer>
  );
}
