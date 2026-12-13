# Multi-Protocol providers

API Access lists **Multi-Protocol** after Meta. Add a named provider, select its
supported protocols, and enter a Base URL for each. The first selected protocol
becomes the default conversion protocol; removing it requires selecting another
default before saving. Credentials, model mappings, headers and proxy settings
use the existing provider group controls.

Supported protocols are OpenAI Chat Completions (`openai`), OpenAI Responses
(`responses`), Anthropic Messages (`anthropic`), and Gemini (`gemini`). Protocol
support applies to every model configured in the group. The endpoint preview
shows the existing API-prefix convention, including Anthropic's `/v1` suffix.

```yaml
api-keys:
  multi-protocol:
    - name: Example gateway
      default-protocol: responses
      responses-transport: auto
      protocol-endpoints:
        responses: https://gateway.example/v1
        anthropic: https://gateway.example/anthropic
      keys:
        - api-key: YOUR_API_KEY
      models:
        - name: example-model
```

Matching incoming protocols use their native endpoint and response format.
Unsupported protocols use the configured default and existing converters on HTTP.
For [Responses WebSocket](responses-websocket.md), `auto` (default) follows the
client on both hops; `http` or a missing native Responses endpoint returns
`websocket_not_supported` before output. The client must resend the complete
turn over HTTP. Set `responses-transport` once for the group, not per key.
Native-capable providers participate in native-priority selection. Provider
resolution uses a request-local copy; concurrent clients cannot change another
request's protocol. Explicit multi-protocol settings take precedence over the
DeepSeek compatibility shortcut. Existing DeepSeek settings are not migrated.
An upstream error does not trigger a switch to a different protocol.

Streaming conversion preserves text deltas exactly, including standalone spaces,
newlines, CRLF, tabs and Unicode text. Responses `response.output_text.delta`
events carry content even when the entire delta is whitespace. This keeps Markdown
headings, fenced code and command arguments intact in Anthropic, OpenAI and Gemini
clients. HTTP chunk boundaries may split a UTF-8 character or an SSE frame without
changing the delivered text.

Run `mvn test -Dtest=ProtocolWhitespaceTest -Dgpg.skip` to verify whitespace and
single-byte stream fragmentation across these output protocols. After packaging,
run `python scripts/protocol_matrix_test.py` for the local HTTP conversion matrix.

The management config node is `api-keys/multi-protocol`. Runtime provider JSON
uses `protocolEndpoints`, with `protocol` and `baseUrl` holding the default.

## OpenCode Go via Responses

In **API Access → Multi-Protocol → Add API Key**, name the service **OpenCode Go**,
select **OpenAI Responses** only and set its Base URL to
`https://opencode.ai/inference/go/openai/v1`. Enter the Go key in the key field.
Add `deepseek-v4.1-flash`, `gpt-6-luna`, `gpt-5.6-luna` and `grok-4.7` manually.
In advanced settings set the prefix to `opencode-go` and check **Require this
prefix for this service** (`force-model-prefix: true` on this group). A prefix
alone still accepts bare names unless globally enforced.

Use the proxy's `/v1` base URL and client key in dcl, with `api: openai-responses`
and model ID `opencode-go/deepseek-v4.1-flash`, for example. The proxy strips
the prefix and forwards `x-dcl-session-id` as the required `x-opencode-session`.
Do not configure a fixed session header. Flash works over Responses even though
the Go catalog lists only Chat Completions for it.

## Verification

- 202 Java tests, 85 focused frontend tests and 13 Rust management tests passed.
- Frontend production build and Rust desktop build passed.
- `python scripts/multi_protocol_test.py`: eight native HTTP cases, protocol
  authentication, backend restart persistence and two conversion cases passed
  with an isolated backend and mock upstream.
- Existing 32-case protocol HTTP matrix passed.
- `frontend/tests/multi-protocol-ui.cjs`: visible Chrome create/save/reload/edit
  passed with mock IPC; screenshots are in `docs/assets/multi-protocol-*.png`.
- The same isolated fixture was also exercised using the locally installed dsb
  CLI in visible Chrome: creating both endpoints, saving, reloading, switching
  the default to Anthropic, and reloading again preserved the selected endpoint.
- Real Tauri acceptance remains unverified: the isolated executable exited in
  its setup hook with `the underlying handle is not available`, before the
  WebView debugging connection became available. The reproduction is
  `frontend/tests/multi-protocol-tauri.cjs`.

For the web console, build the frontend before packaging the JAR. With Playwright
and Chromium available, run `npm run test:ui:multi-protocol-web` from `frontend/`
to test the packaged page and management API over non-localhost HTTP. Desktop
updates also require rebuilding the desktop frontend.
