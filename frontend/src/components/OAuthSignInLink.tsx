import { useRef } from 'react';
import { Copy, ExternalLink } from 'lucide-react';
import type { UseAppNoticeReturn } from '../appNotice';
import { useI18n } from '../i18n';
import { copyText } from '../services/clipboard';

type Props = {
  url: string;
  onOpen: (url: string) => void;
  showNotice: UseAppNoticeReturn['showNotice'];
  iconSize?: number;
};

export function OAuthSignInLink({ url, onOpen, showNotice, iconSize = 15 }: Props) {
  const { t } = useI18n();
  const link = useRef<HTMLDivElement>(null);

  const copyLink = async () => {
    const copied = await copyText(url);
    if (link.current?.textContent !== url) return;
    if (copied) {
      showNotice({ key: 'oauth.linkCopied' }, 'success');
    } else {
      window.getSelection()?.selectAllChildren(link.current);
      showNotice({ key: 'oauth.linkCopyFailed' }, 'info');
    }
  };

  return <>
    <div className="oauth-auth-url-label">{t('oauth.authorizationLink')}</div>
    <div ref={link} className="oauth-auth-url-value" title={url}>{url}</div>
    <div className="oauth-auth-url-actions">
      <button type="button" className="secondary-button compact-button" onClick={() => void copyLink()}>
        <Copy size={iconSize} aria-hidden="true" />{t('oauth.copyLink')}
      </button>
      <button type="button" className="secondary-button compact-button" onClick={() => onOpen(url)}>
        <ExternalLink size={iconSize} aria-hidden="true" />{t('oauth.openLink')}
      </button>
    </div>
  </>;
}
