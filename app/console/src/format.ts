import { useEffect, useRef } from 'react';

const inr = new Intl.NumberFormat('en-IN', { style: 'currency', currency: 'INR' });

// Amounts are integer paise everywhere in the API; the console shows rupees (₹1 = 100 paise).
export function rupees(paise: number): string {
  return inr.format(paise / 100);
}

export function shortTime(iso: string): string {
  return new Date(iso).toLocaleTimeString();
}

export function errorText(error: unknown): string {
  return error instanceof Error ? error.message : String(error);
}

// Runs `tick` now and then every `ms` while `enabled` (auto-refresh of the live views).
export function useInterval(tick: () => void, ms: number, enabled = true) {
  const latest = useRef(tick);
  latest.current = tick;
  useEffect(() => {
    if (!enabled) return;
    latest.current();
    const id = window.setInterval(() => latest.current(), ms);
    return () => window.clearInterval(id);
  }, [ms, enabled]);
}
