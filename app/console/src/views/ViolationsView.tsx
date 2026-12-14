import { useState } from 'react';
import type { AdminApi, BulkCorrection, VersionSummary, ViolationReport } from '../api';
import { errorText, rupees, shortTime, useInterval } from '../format';

type Props = { api: AdminApi; live: boolean };

// What the reconciler found, per app version (git commit). After the release gate has rolled a
// bad version back, "Repair" posts one correction per broken transaction against the tenant's
// settlement account; the next reconciler pass (within 5 s) marks the violations resolved.
export function ViolationsView({ api, live }: Props) {
  const [summary, setSummary] = useState<VersionSummary[]>([]);
  const [selected, setSelected] = useState<string>();
  const [report, setReport] = useState<ViolationReport>();
  const [repair, setRepair] = useState<BulkCorrection>();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');

  useInterval(() => {
    api.violationSummary()
      .then((s) => {
        setSummary(s);
        setError('');
      })
      .catch((e) => setError(errorText(e)));
    if (selected) api.violations(selected).then(setReport).catch((e) => setError(errorText(e)));
  }, 3000, live);

  function open(version: string) {
    setSelected(version);
    setRepair(undefined);
    api.violations(version).then(setReport).catch((e) => setError(errorText(e)));
  }

  async function repairVersion(version: string) {
    if (!window.confirm(`Post corrections for every broken transaction written by ${version}?`)) return;
    setBusy(true);
    try {
      setRepair(await api.repairVersion(version));
    } catch (e) {
      setError(errorText(e));
    } finally {
      setBusy(false);
    }
  }

  const totalOpen = summary.reduce((sum, s) => sum + s.open, 0);

  return (
    <section>
      <h2>
        Ledger violations{' '}
        <span className={`badge ${totalOpen === 0 ? 'ok' : 'limited'}`}>
          {totalOpen === 0 ? 'books balanced' : `${totalOpen} open`}
        </span>
      </h2>
      <p className="muted">The reconciler re-checks every ledger rule every 5 seconds and blames the version that wrote the bad data.</p>
      {error && <p className="error">{error}</p>}
      <table>
        <thead>
          <tr>
            <th>Version</th>
            <th className="num">Open</th>
            <th className="num">Resolved</th>
            <th>Last found</th>
            <th />
          </tr>
        </thead>
        <tbody>
          {summary.length === 0 && (
            <tr><td colSpan={5} className="muted">No violation has ever been found.</td></tr>
          )}
          {summary.map((s) => (
            <tr key={s.appVersion} className={s.appVersion === selected ? 'selected' : ''}>
              <td><code>{s.appVersion}</code></td>
              <td className={`num ${s.open > 0 ? 'negative' : ''}`}>{s.open}</td>
              <td className="num">{s.resolved}</td>
              <td>{shortTime(s.lastFoundAt)}</td>
              <td className="buttons">
                <button onClick={() => open(s.appVersion)}>Show</button>
                {s.open > 0 && (
                  <button className="primary" disabled={busy} onClick={() => repairVersion(s.appVersion)}>Repair</button>
                )}
              </td>
            </tr>
          ))}
        </tbody>
      </table>

      {repair && (
        <p className="ok">
          Posted {repair.corrected} correction(s) for {repair.version}.
          {repair.notCorrected.length > 0 && ` ${repair.notCorrected.length} need a person: ${repair.notCorrected.join('; ')}`}
        </p>
      )}

      {report && selected && (
        <>
          <h3>Violations written by <code>{selected}</code> ({report.open} open of {report.total})</h3>
          <table>
            <thead>
              <tr>
                <th>Rule</th>
                <th>Transaction / account</th>
                <th className="num">Off by</th>
                <th>Detail</th>
                <th>Status</th>
              </tr>
            </thead>
            <tbody>
              {report.violations.slice(0, 100).map((v) => (
                <tr key={v.id}>
                  <td>{v.kind}</td>
                  <td>{v.transactionId ? `tx #${v.transactionId}` : `account #${v.accountId}`}</td>
                  <td className="num">{rupees(v.amountPaise)}</td>
                  <td>{v.detail}</td>
                  <td>{v.resolvedAt ? <span className="badge ok">resolved {shortTime(v.resolvedAt)}</span> : <span className="badge limited">open</span>}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </>
      )}
    </section>
  );
}
