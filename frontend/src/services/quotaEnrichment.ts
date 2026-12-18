import { enrichCodexResetCredits, enrichXaiQuotaPlan, providerForFile, quotaKey, type AuthFile, type QuotaState } from './quotaService';
import { commitQuotaCacheIfCurrent, getQuotaCacheSnapshot, updateQuotaCache } from './quotaCache';

export async function commitFetchedQuota(generation: number, file: AuthFile, quota: QuotaState) {
  const key = quotaKey(file);
  const previous = getQuotaCacheSnapshot()[key];
  const provider = providerForFile(file);
  const snapshot = provider === 'codex' && quota.status === 'success' ? { ...quota, resetCreditsPending: true } : quota;
  const committed = commitQuotaCacheIfCurrent(generation, () => {
    updateQuotaCache((current) => ({ ...current, [key]: snapshot }));
  });
  if (!committed || snapshot.status !== 'success' || (provider !== 'codex' && provider !== 'xai')) return;
  const enriched = provider === 'codex'
    ? await enrichCodexResetCredits(file, snapshot, previous)
    : await enrichXaiQuotaPlan(file, snapshot).catch(() => snapshot);
  if (enriched === snapshot || getQuotaCacheSnapshot()[key] !== snapshot) return;
  commitQuotaCacheIfCurrent(generation, () => {
    updateQuotaCache((current) => ({ ...current, [key]: enriched }));
  });
}
