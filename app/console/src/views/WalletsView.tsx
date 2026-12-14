import { useEffect, useState } from 'react';
import type { Account, AdminApi, Tenant } from '../api';
import { errorText, rupees, useInterval } from '../format';

type Props = { api: AdminApi; live: boolean };

// One tenant's accounts with their balances. Because every transaction is double-entry, all of a
// tenant's balances together always add up to exactly zero: the total row shows it.
export function WalletsView({ api, live }: Props) {
  const [tenants, setTenants] = useState<Tenant[]>([]);
  const [tenantId, setTenantId] = useState<number>();
  const [accounts, setAccounts] = useState<Account[]>([]);
  const [error, setError] = useState('');

  useEffect(() => {
    api.tenants()
      .then((t) => {
        setTenants(t);
        setTenantId((current) => current ?? t[0]?.id);
      })
      .catch((e) => setError(errorText(e)));
  }, [api]);

  useInterval(() => {
    if (!tenantId) return;
    api.accounts(tenantId)
      .then((a) => {
        setAccounts(a);
        setError('');
      })
      .catch((e) => setError(errorText(e)));
  }, 3000, live && tenantId !== undefined);

  const total = accounts.reduce((sum, a) => sum + a.balancePaise, 0);

  return (
    <section>
      <h2>Wallets and balances</h2>
      <label>
        Tenant{' '}
        <select value={tenantId ?? ''} onChange={(e) => setTenantId(Number(e.target.value))}>
          {tenants.map((t) => (
            <option key={t.id} value={t.id}>{t.name}</option>
          ))}
        </select>
      </label>
      {error && <p className="error">{error}</p>}
      <table>
        <thead>
          <tr>
            <th>Account</th>
            <th>Kind</th>
            <th>Customer</th>
            <th className="num">Balance</th>
          </tr>
        </thead>
        <tbody>
          {accounts.map((a) => (
            <tr key={a.id}>
              <td>#{a.id}</td>
              <td><span className={`badge ${a.kind.toLowerCase()}`}>{a.kind}</span></td>
              <td>{a.externalRef ?? <span className="muted">{a.kind === 'SETTLEMENT' ? 'money owed to the tenant\'s bank' : 'fees collected'}</span>}</td>
              <td className={`num ${a.balancePaise < 0 ? 'negative' : ''}`}>{rupees(a.balancePaise)}</td>
            </tr>
          ))}
        </tbody>
        <tfoot>
          <tr>
            <td colSpan={3}>All balances together (double-entry: always zero)</td>
            <td className={`num ${total === 0 ? 'ok' : 'negative'}`}>{rupees(total)} {total === 0 ? '✓' : '✗'}</td>
          </tr>
        </tfoot>
      </table>
    </section>
  );
}
