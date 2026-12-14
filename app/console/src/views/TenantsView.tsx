import { useState } from 'react';
import type { AdminApi, Tenant, Usage } from '../api';
import { errorText, rupees, useInterval } from '../format';

type Props = { api: AdminApi; live: boolean };

// Tenants with their fee and rate limit, and usage metering: transfers, volume and fees.
export function TenantsView({ api, live }: Props) {
  const [tenants, setTenants] = useState<Tenant[]>([]);
  const [usage, setUsage] = useState<Record<number, Usage>>({});
  const [error, setError] = useState('');

  useInterval(() => {
    Promise.all([api.tenants(), api.usage()])
      .then(([t, u]) => {
        setTenants(t);
        setUsage(Object.fromEntries(u.map((row) => [row.tenantId, row])));
        setError('');
      })
      .catch((e) => setError(errorText(e)));
  }, 5000, live);

  return (
    <section>
      <h2>Tenants and usage</h2>
      {error && <p className="error">{error}</p>}
      <table>
        <thead>
          <tr>
            <th>Tenant</th>
            <th className="num">Fee</th>
            <th className="num">Rate limit</th>
            <th className="num">Transfers</th>
            <th className="num">Volume</th>
            <th className="num">Fees earned</th>
            <th className="num">Transfers (24 h)</th>
            <th className="num">Top-ups</th>
          </tr>
        </thead>
        <tbody>
          {tenants.map((t) => {
            const u = usage[t.id];
            return (
              <tr key={t.id}>
                <td>
                  <strong>{t.name}</strong> <span className="muted">#{t.id} · {t.slug}</span>
                </td>
                <td className="num">{(t.feeBps / 100).toFixed(2)}%</td>
                <td className="num">{t.rateLimitRps}/s, burst {t.rateLimitBurst}</td>
                <td className="num">{u?.transfers ?? 0}</td>
                <td className="num">{rupees(u?.transferVolumePaise ?? 0)}</td>
                <td className="num">{rupees(u?.feesPaise ?? 0)}</td>
                <td className="num">{u?.transfersLast24h ?? 0}</td>
                <td className="num">{rupees(u?.topUpVolumePaise ?? 0)}</td>
              </tr>
            );
          })}
        </tbody>
      </table>
    </section>
  );
}
