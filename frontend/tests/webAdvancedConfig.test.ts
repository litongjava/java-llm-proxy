import { afterEach, beforeEach, describe, expect, it } from 'bun:test';
import { webInvoke } from '../src/services/webBackend';

type FetchCall = { url: string; method: string; body: unknown };

describe('web mode advanced config commands', () => {
  let originalWindow: PropertyDescriptor | undefined;
  let originalFetch: typeof fetch;
  let calls: FetchCall[];
  let configDoc: Record<string, unknown>;

  beforeEach(() => {
    calls = [];
    configDoc = {
      requests: { 'proxy-url': '' },
      routing: { strategy: 'round-robin', 'session-affinity': false, 'session-affinity-ttl': '' },
      access: { 'api-keys': ['sk-existing'] },
    };
    originalWindow = Object.getOwnPropertyDescriptor(globalThis, 'window');
    Object.defineProperty(globalThis, 'window', {
      configurable: true,
      writable: true,
      value: {
        localStorage: { getItem: () => null },
        setTimeout: globalThis.setTimeout,
        clearTimeout: globalThis.clearTimeout,
      },
    });
    originalFetch = globalThis.fetch;
    globalThis.fetch = (async (url: string | URL | Request, init?: RequestInit) => {
      const target = String(url);
      const method = init?.method ?? 'GET';
      const body = typeof init?.body === 'string' && init.body ? JSON.parse(init.body) : null;
      calls.push({ url: target, method, body });

      if (target === '/api/webui/settings') {
        const requests = (configDoc.requests ?? {}) as Record<string, unknown>;
        const routing = (configDoc.routing ?? {}) as Record<string, unknown>;
        const access = (configDoc.access ?? {}) as Record<string, unknown>;
        const apiKeys = Array.isArray(access['api-keys'])
          ? (access['api-keys'] as string[]).map((apiKey, index) => ({ apiKey, remark: `desktop-${index + 1}` }))
          : [];
        return new Response(JSON.stringify({
          ok: true,
          data: {
            gui: { host: '127.0.0.1', port: 8318 },
            core: {
              host: '127.0.0.1',
              port: '8318',
              allowLan: false,
              managementSecretConfigured: true,
              apiKeys,
              debug: false,
              commercialMode: false,
              loggingToFile: false,
              logsMaxTotalSizeMb: '0',
              errorLogsMaxFiles: '10',
              usageStatisticsEnabled: true,
              redisUsageQueueRetentionSeconds: '60',
              routingStrategy: routing.strategy ?? 'round-robin',
              proxyUrl: requests['proxy-url'] ?? '',
              proxyOverride: true,
              routingSessionAffinity: Boolean(routing['session-affinity']),
              routingSessionAffinityTtl: String(routing['session-affinity-ttl'] ?? ''),
              disableCooling: false,
              requestRetry: '3',
              maxRetryCredentials: '0',
              maxRetryInterval: '30',
              streamingBootstrapRetries: '0',
            },
            tls: { enabled: false, cert: '', key: '' },
          },
        }), { status: 200, headers: { 'Content-Type': 'application/json' } });
      }

      if (target === '/v8/management/config' && method === 'GET') {
        return new Response(JSON.stringify({ ok: true, data: configDoc }), {
          status: 200,
          headers: { 'Content-Type': 'application/json' },
        });
      }

      if (target === '/v8/management/config' && method === 'POST') {
        const mutation = body as { operation: string; value: Record<string, unknown> };
        if (mutation.operation === 'PUT') configDoc = structuredClone(mutation.value);
        return new Response(JSON.stringify({ ok: true, data: null }), {
          status: 200,
          headers: { 'Content-Type': 'application/json' },
        });
      }

      if (target.startsWith('/v8/management/config/') && method === 'POST') {
        const node = target.slice('/v8/management/config/'.length);
        const mutation = body as { operation: string; value: unknown };
        const segments = node.split('/');
        let cursor = configDoc;
        for (const segment of segments.slice(0, -1)) {
          if (!cursor[segment] || typeof cursor[segment] !== 'object') cursor[segment] = {};
          cursor = cursor[segment] as Record<string, unknown>;
        }
        const leaf = segments[segments.length - 1];
        if (mutation.operation === 'DELETE') delete cursor[leaf];
        else cursor[leaf] = mutation.value;
        return new Response(JSON.stringify({ ok: true, data: null }), {
          status: 200,
          headers: { 'Content-Type': 'application/json' },
        });
      }

      return new Response(JSON.stringify({ ok: false, msg: `Unhandled ${method} ${target}` }), {
        status: 404,
        headers: { 'Content-Type': 'application/json' },
      });
    }) as typeof fetch;
  });

  afterEach(() => {
    if (originalWindow) Object.defineProperty(globalThis, 'window', originalWindow);
    else Reflect.deleteProperty(globalThis, 'window');
    globalThis.fetch = originalFetch;
  });

  it('saves Proxy URL to requests/proxy-url and normalizes numeric core fields', async () => {
    const saved = await webInvoke<Record<string, unknown>>('save_network_endpoint_settings', {
      settings: {
        host: '127.0.0.1',
        port: 8318,
        proxyUrl: 'http://127.0.0.1:7890',
        proxyOverride: true,
      },
    });

    expect(saved.proxyUrl).toBe('http://127.0.0.1:7890');
    expect(saved.port).toBe(8318);
    expect(saved.requestRetry).toBe(3);
    expect(calls.some((call) => call.url === '/v8/management/config/requests/proxy-url')).toBe(true);
    expect((configDoc.requests as Record<string, unknown>)['proxy-url']).toBe('http://127.0.0.1:7890');
  });

  it('rejects invalid Proxy URL before mutating server config', async () => {
    await expect(webInvoke('save_network_endpoint_settings', {
      settings: { host: '127.0.0.1', port: 8318, proxyUrl: 'ftp://127.0.0.1:21', proxyOverride: true },
    })).rejects.toThrow('Invalid proxy URL');
    expect(calls).toHaveLength(0);
  });

  it('updates API keys, routing strategy, and sensitive words', async () => {
    const added = await webInvoke<{ apiKeys: Array<{ apiKey: string }> }>('add_core_api_key', {
      apiKey: 'sk-new',
      remark: 'New',
    });
    expect(added.apiKeys.map((entry) => entry.apiKey)).toEqual(['sk-existing', 'sk-new']);

    const routed = await webInvoke<{ routingStrategy: string }>('set_core_routing_strategy', {
      strategy: 'fill-first',
    });
    expect(routed.routingStrategy).toBe('fill-first');

    const words = await webInvoke<{ antigravitySensitiveWords: string[]; devinSensitiveWords: string[] }>(
      'save_core_sensitive_words_settings',
      { settings: { antigravitySensitiveWords: ['Claude', ''], devinSensitiveWords: ['Secret'] } },
    );
    expect(words).toEqual({ antigravitySensitiveWords: ['Claude'], devinSensitiveWords: ['Secret'] });
    expect(await webInvoke('get_core_sensitive_words_settings')).toEqual(words);
  });

  it('applies extended config changes and detects optimistic concurrency conflicts', async () => {
    const result = await webInvoke<{ config: Record<string, unknown>; restartRequired: boolean }>(
      'save_extended_core_config',
      {
        changes: [{
          path: ['routing', 'strategy'],
          value: 'weighted-round-robin',
          remove: false,
          expected: 'round-robin',
          expectedExists: true,
        }],
      },
    );
    expect((result.config.routing as Record<string, unknown>).strategy).toBe('weighted-round-robin');
    expect(result.restartRequired).toBe(false);

    await expect(webInvoke('save_extended_core_config', {
      changes: [{
        path: ['routing', 'strategy'],
        value: 'fill-first',
        remove: false,
        expected: 'round-robin',
        expectedExists: true,
      }],
    })).rejects.toThrow('Configuration changed on disk');
  });
});
