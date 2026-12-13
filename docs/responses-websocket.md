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
SSE lines. Only a valid first event establishes a working turn, not a 101 or ping.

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
   connection is not displaced by a negative hint from another session.

Immediate reasons include `configured_http`, `non_responses`, `http_executor`,
`upgrade_<status>` (e.g. 404, 405, 426 or 503), `connect_failed`,
`closed_before_event` and `protocol_error` (including invalid JSON, binary or
non-Responses frames). A cached result is prefixed `cached_`. The upgrade and
first event share a five-second wait per attempt (`upgrade_timeout` or
`first_event_timeout`); allow for this and network latency in client deadlines.

**Never replay after any delivered event**, including `response.created`,
text/reasoning deltas and tool calls. A later malformed event or disconnect
may produce `websocket_error` (502) or a close, never a fallback signal.
`response.failed`, `response.incomplete` and genuine upstream errors are not
evidence of missing WebSocket support. An accepted but silent upstream may have
received the request: the proxy can ensure single local accounting, not that
the provider did no work before disconnecting.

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
