import { createRoot } from 'react-dom/client';
import { mockIPC } from '@tauri-apps/api/mocks';
import { RequestDetailDialog } from '../../src/components/RequestDetailDialog';
import { I18nProvider } from '../../src/i18n';
import '../../src/styles/index.css';

localStorage.setItem('easy-cli-proxy-api.locale', 'en');
Object.assign(window, { isTauri: true });
const media = '[media omitted: audio/wav, 256104 base64 chars]';
const plain = location.search === '?plain';
const input = plain ? 'Hello' : [{ type: 'function_call_output', call_id: 'call_1', output: [
  { type: 'input_audio', audio_url: media }, { type: 'input_text', text: 'Read complete' },
] }];
Object.defineProperty(navigator, 'clipboard', { value: { writeText: async (text: string) => { (window as any).copied = text; } } });
mockIPC((command, args) => {
  if (command === 'set_app_locale') return args?.locale;
  if (command !== 'get_proxy_request_detail') throw new Error(command);
  if (args?.format) return { protocol: 'responses', prompt: `## TOOL RESULT\n\n\`${media}\`\n\nRead complete`, response: 'lemon' };
  return { id: 'test', method: 'POST', path: '/v1/responses', protocol: 'responses', status: 200,
    requestHeaders: {}, upstreamRequestHeaders: {}, responseHeaders: {}, requestBody: JSON.stringify({ input }),
    upstreamRequestBody: JSON.stringify({ input }), responseBody: 'lemon' };
});
createRoot(document.getElementById('root')!).render(<I18nProvider>
  <RequestDetailDialog requestId="media-test" onClose={() => {}} />
</I18nProvider>);
