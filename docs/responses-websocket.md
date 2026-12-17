# Responses WebSocket contract

**The client chooses the transport for both hops.** POST always goes to HTTP
(including SSE). An upgraded Responses turn only goes to a WebSocket. The
proxy does not convert WebSocket events to or from HTTP, resend a declined
turn, or reconstruct conversation history.

## Choosing a route

Use the same path and client credentials as for POST. Send an authenticated
WebSocket GET to `/v1/responses`, `/backend-api/codex/responses`, or a registered
`/tools/{tool}/v1/responses` path. For example, use `Authorization: Bearer` with
the proxy client key and send a stable `X-Dcl-Session-Id` on both transports.
`/responses/compact` remains a separate POST operation. Realtime and Live
are separate protocols.

The proxy adds `X-LLM-Proxy-Responses-WebSocket: 1` to the **101** upgrade.
This announces the proxy contract, **not** support for any model. There is no
greeting or extra probe request. Send a JSON text message, for example:

```json
{"type":"response.create","model":"opencode-go/gpt-6-luna","store":false,"input":[{"role":"user","content":"Hello"}]}
```

The proxy resolves the model on each turn using the tool scope, prefix rules,
aliases and provider configuration. A native Responses endpoint is preferred
even when the group's default conversion protocol is different. The upstream
uses the configured HTTP(S) API prefix with WS(S) and `/responses`, the selected
credential, custom headers, outbound proxy and provider-specific adaptations.
For example, OpenCode Go gets `x-opencode-session`, and Grok gets the same
tool schema correction as on POST. The stream consists of JSON text events, not
SSE lines. Only a known Responses lifecycle, output or error event establishes
a turn, not a 101, a ping or a vendor event.

The proxy offers `permessage-deflate` on **upstream Responses WebSockets** only.
If the server omits this extension from its 101 response, frames stay uncompressed
on that connection without a retry. The client-facing handshake is independent;
never forward `Sec-WebSocket-Extensions` between hops. Realtime and HTTP are
unchanged. Compression does not remove `tools` or any other request field. The
captured JSON is not a measure of compressed network traffic.

For example, Codex normally sends `codex.rate_limits`, `codex.response.metadata`,
then `response.created`. The proxy holds the first two messages until the third
arrives, then sends **all three** in wire order with their original bytes. JSON
keepalives and other unknown events are handled the same way. They neither prove
support nor restart the deadline. A declined turn discards the held messages.
Once accepted, events such as `response.metadata`, `responsesapi.websocket_timing`
and future extensions pass through immediately. Until acceptance, the buffer is
bounded by the message limit including per-frame overhead; excess is a local
413 `BODY_LIMIT`, not permission to resend. Codex sockets preserve the signed
reasoning and compaction window by default, even on a fresh proxy.

In **API Access → Codex or Multi-Protocol → Advanced settings → Connection and
routing**, choose **Group Responses transport**. In YAML set `responses-transport`
on the group, not individual keys:

```yaml
api-keys:
  multi-protocol:
    - name: Example
      responses-transport: auto
      default-protocol: responses
      protocol-endpoints:
        responses: https://gateway.example/v1
      keys:
        - api-key: YOUR_API_KEY
```

`auto` (also the default when absent) follows the client. `http` declines
WebSocket turns before contacting the upstream. This is not a switch that
upgrades HTTP clients. Chat/Messages/Gemini conversions require HTTP on both
hops. API Access Responses keys, Multi-Protocol and Codex OAuth use the same
socket implementation.

## Client-owned fallback

If the route cannot serve WebSocket, the **first and only** event for the
declined turn is shaped like this (the ID is an opaque string):

```json
{"type":"error","status":400,"error":{"type":"invalid_request_error","code":"websocket_not_supported","reason":"upgrade_426","fallback_id":"123","message":"Resend the full turn once over HTTP"}}
```

1. Match `error.code`, not the human message, `status` alone or `reason`.
   On `websocket_not_supported` before any output, discard the incremental
   base. A transport-level refusal of the client upgrade also permits HTTP,
   but credentials, quota, permissions and model errors are real errors.
2. **The client** sends the turn **once in full** as a normal POST to the same
   path. Omit `type: response.create` and `previous_response_id`; include the
   complete current input window, including prior assistant items, tool calls,
   results and required compaction items. Set `stream: true` for SSE. Do not
   send a delta as if it were the full prompt. If the client lacks history it
   must recover it before resending.
3. For diagnostics, copy `error.fallback_id` to `X-LLM-Proxy-Fallback-Id` on
   that POST. This optional ID is not sent upstream or used for authorization.
   For up to 60 seconds the proxy matches it once against the same client,
   path and requested model. Without it the same session ID is a best-effort
   match. Refusals go to the log, not the usage queue. The POST has its own
   request ID and one usage record. Request Detail shows `transport`,
   `upstreamTransport` and, on a match, `fallbackReason`. A log value of
   `upstream=none` means the turn did not open an upstream connection.
4. Remember missing support briefly per endpoint **and model**, then probe
   again with a full turn. The proxy keeps at most 256 endpoint/model hints:
   negative for 30 seconds or 3 seconds after recent success. A live incremental
   connection is not displaced by a negative hint from another session. Codex
   accounts bypass these endpoint hints. The separate one-shot rule below
   never affects other sessions on the shared service.

Immediate reasons include `configured_http`, `non_responses`, `http_executor`,
`upgrade_<status>` (e.g. 404, 405, 426 or 503), `connect_failed`,
`closed_before_event` and `protocol_error` (unparseable data or a binary frame,
not an unfamiliar JSON event type). An upstream JSON `error` with code
`protocol_error` is itself a real error and is forwarded as sent. A cached
result is prefixed `cached_`. The upgrade and
first event share a five-second wait per attempt (`upgrade_timeout` or
`first_event_timeout`); allow for this and network latency in client deadlines.

For a new DCL socket's first full `response.create` (at least 2 MiB after
decompression, matching `X-Dcl-Session-Id`, identified provider), the proxy
counts up to one second of preparation since socket open against those five
seconds. This leaves four to five seconds for the first upstream attempt.
An eligible `first_event_timeout` is not cached against the entire endpoint.

If the client resends over HTTP within 60 seconds with the matching fallback
ID, owner, path, requested model and DCL session, the proxy can skip **one**
more upstream probe for that combination, provider ID and resolved model.
The next eligible large full turn on a new socket within 90 seconds gets
`session_first_event_timeout` before any upstream connection. The client still
owns the POST. This checks arrival of the resend, not its eventual success.
The hint is in memory only (up to 256 entries); consuming it does not renew it.
Cancellation, a best-effort match or an incremental turn cannot arm it. A slow
but working upstream may miss the shorter deadline or be skipped once after
recovery.

**Never replay after any delivered event**, including `response.created`,
text/reasoning deltas and tool calls. A later malformed event or disconnect
may produce `websocket_error` (502) or a close, never a fallback signal.
`response.failed`, `response.incomplete` and genuine upstream errors are not
evidence of missing WebSocket support. An accepted but silent upstream may have
received the request: the proxy can ensure single local accounting, not that
the provider did no work before disconnecting.

Clients predating the `websocket_not_supported` contract see a 400 error
**inside** a successful upgrade, not a failed GET. They cannot automatically
recover from a decline. This can affect a previously working slow first event,
a 5xx upgrade that previously found another credential, or an endpoint that
only worked because the old proxy tried WebSocket despite its configured
protocol. For these clients force HTTP **on the client**, not the proxy group,
or upgrade the client. Existing `previous_response_not_found` and connection
limit handling still apply separately.

## Continuity and errors

- One active turn per socket. Parallel sessions use separate connections.
  `response.create` during a turn gets `response_in_progress` (409) without
  disturbing the active turn. `{"type":"response.cancel"}` cancels an active
  turn (`response_cancelled`, 499) and invalidates its upstream connection.
- For an incremental turn send the preceding response's `response.id` as
  `previous_response_id` with only new items on the **same** connection, model
  and account. The proxy stores no replay history. If the base is missing after
  reconnect, account change, rotation or restart, `previous_response_not_found`
  (400) means resend **full input** without the ID. It does not disable sockets.
- The proxy stops reusing an upstream connection at 55 minutes. An upstream
  `websocket_connection_limit_reached` (60-minute limit) invalidates the
  connection and is forwarded. Start the next turn with a full input window on
  a fresh connection. Default message limit is 32 MiB (including fragments;
  close 1009); idle timeout is 600 seconds (close 1001). Pings are not turns.
- Local validation uses `invalid_request_error` (400); routing can return
  `NO_PROVIDER` or `PROVIDERS_COOLING` (503). A bad proxy key fails the GET
  with HTTP 401. Upstream 401/402/403/429 rejections retain their status with
  `upstream_handshake_failed` and `headers.retry-after` when supplied. Model
  rejections retain their code (or `model_not_found`). Upstream error events
  keep their wire format. Existing credential refresh and eligible full-turn
  failover are WebSocket-only and never replay delivered events or move a delta
  to another credential.

After packaging, run `python scripts/responses_websocket_test.py`,
`python scripts/websocket_integration_test.py` and `python scripts/protocol_matrix_test.py`
against isolated local peers. `frontend/tests/multi-protocol-web.cjs` checks
the packaged web settings and the matched HTTP resend in Request Detail.
To compare a previous JAR with the same synthetic Codex event sequences, run
`PROXY_JAR=/path/to/old.jar python scripts/websocket_integration_test.py codex_wire`
and compare its frame digest with the default JAR. Each run checks individual
frame payloads, request fields, stored response captures and usage.
