// Typed client for the ledger API. The console is served by the API itself, so every path is
// relative (same origin): no CORS, no API URL to configure.

export type Tenant = {
  id: number;
  slug: string;
  name: string;
  feeBps: number;
  rateLimitRps: number;
  rateLimitBurst: number;
  createdAt: string;
};

export type Usage = {
  tenantId: number;
  slug: string;
  name: string;
  transfers: number;
  transferVolumePaise: number;
  feesPaise: number;
  topUps: number;
  topUpVolumePaise: number;
  transfersLast24h: number;
  transferVolumeLast24hPaise: number;
  feesLast24hPaise: number;
};

export type Account = {
  id: number;
  kind: 'WALLET' | 'SETTLEMENT' | 'FEE';
  externalRef: string | null;
  balancePaise: number;
  createdAt: string;
};

export type Entry = { accountId: number; accountKind: string; amountPaise: number };

export type LedgerTransaction = {
  id: number;
  tenantId: number;
  kind: 'TOPUP' | 'TRANSFER' | 'ADJUSTMENT';
  idempotencyKey: string;
  amountPaise: number;
  feePaise: number;
  appVersion: string;
  correctsTransactionId: number | null;
  createdAt: string;
  entries: Entry[];
};

export type Violation = {
  id: number;
  kind: string;
  tenantId: number;
  transactionId: number | null;
  accountId: number | null;
  appVersion: string;
  amountPaise: number;
  detail: string;
  foundAt: string;
  resolvedAt: string | null;
};

export type VersionSummary = { appVersion: string; open: number; resolved: number; lastFoundAt: string };
export type ViolationReport = { version: string | null; open: number; total: number; violations: Violation[] };
export type BulkCorrection = { version: string; corrected: number; correctionIds: number[]; notCorrected: string[] };
export type Problem = { title?: string; status?: number; detail?: string; code?: string };

export class ApiError extends Error {
  readonly status: number;
  readonly problem: Problem | null;

  constructor(status: number, problem: Problem | null) {
    super(problem?.detail ?? `HTTP ${status}`);
    this.status = status;
    this.problem = problem;
  }
}

async function call<T>(path: string, token: string, init: RequestInit = {}): Promise<T> {
  const response = await fetch(path, {
    ...init,
    headers: { Authorization: `Bearer ${token}`, 'Content-Type': 'application/json', ...init.headers },
  });
  const text = await response.text();
  const body = text ? JSON.parse(text) : null;
  if (!response.ok) {
    throw new ApiError(response.status, body);
  }
  return body as T;
}

// Operator calls, made with the ADMIN_TOKEN ("make keys").
export function adminApi(token: string) {
  return {
    tenants: () => call<Tenant[]>('/admin/tenants', token),
    usage: () => call<Usage[]>('/admin/usage', token),
    accounts: (tenantId: number) => call<Account[]>(`/admin/tenants/${tenantId}/accounts`, token),
    transactions: (tenantId?: number, beforeId?: number) => {
      const query = new URLSearchParams({ limit: '30' });
      if (tenantId) query.set('tenantId', String(tenantId));
      if (beforeId) query.set('beforeId', String(beforeId));
      return call<LedgerTransaction[]>(`/admin/transactions?${query}`, token);
    },
    violationSummary: () => call<VersionSummary[]>('/admin/violations/summary', token),
    violations: (version: string) =>
      call<ViolationReport>(`/admin/violations?version=${encodeURIComponent(version)}&status=all`, token),
    repairVersion: (version: string) =>
      call<BulkCorrection>(`/admin/corrections/version/${encodeURIComponent(version)}`, token, { method: 'POST' }),
  };
}

export type AdminApi = ReturnType<typeof adminApi>;

// What a tenant API call returned, kept whole so the transfer form can show replays and 429s.
export type TenantCallResult = {
  at: string;
  request: string;
  idempotencyKey?: string;
  status: number;
  replayed: string | null;
  retryAfter: string | null;
  body: unknown;
};

// Calls the tenant API with a tenant's own key, exactly as a business's backend would.
export async function tenantCall(key: string, path: string, body: object, idempotencyKey?: string): Promise<TenantCallResult> {
  const headers: Record<string, string> = { Authorization: `Bearer ${key}`, 'Content-Type': 'application/json' };
  if (idempotencyKey) headers['Idempotency-Key'] = idempotencyKey;
  const response = await fetch(path, { method: 'POST', headers, body: JSON.stringify(body) });
  const text = await response.text();
  return {
    at: new Date().toLocaleTimeString(),
    request: `POST ${path}`,
    idempotencyKey,
    status: response.status,
    replayed: response.headers.get('Idempotent-Replayed'),
    retryAfter: response.headers.get('Retry-After'),
    body: text ? JSON.parse(text) : null,
  };
}

export async function fetchVersion(): Promise<{ version: string; commit: string }> {
  const response = await fetch('/version');
  return response.json();
}
