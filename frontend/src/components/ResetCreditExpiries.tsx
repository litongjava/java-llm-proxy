import { useI18n } from '../i18n';
import { formatQuotaTimestamp, quotaResetExpiries, type QuotaState } from '../services/quotaService';
import './ResetCreditExpiries.css';

export function ResetCreditExpiries({ quota, codex }: { quota: QuotaState; codex: boolean }) {
  const { locale, t } = useI18n();
  const expiries = quotaResetExpiries(quota);
  const notice = codex && quota.resetCreditsError
    ? quota.resetCreditsStale ? t('quota.codex.cachedResets', { count: quota.resetCredits! }) : t('quota.codex.resetDetailsUnavailable')
    : '';
  if (!expiries.length && !notice) return null;
  return <div className="reset-credit-expiries">
    {notice ? <span role="status">{notice}</span> : null}
    {expiries.length ? <ol>{expiries.map((expiry, index) => <li key={`${expiry}-${index}`}>
      <span>{t('quota.resetCreditExpiry', { index: index + 1 })}</span>
      <span>{formatQuotaTimestamp(expiry, locale)}</span>
    </li>)}</ol> : null}
  </div>;
}
