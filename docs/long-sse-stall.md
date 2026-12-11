# I1: where the two long Responses streams stopped

**Resolved (2026-12-11): the stall was in dcl, not in the relay or upstream.** dcl's 90 s idle timer waited for the next *decoded* event, and its Responses decoder emits nothing for individual `function_call_arguments.delta` events, so a tool call whose arguments streamed for more than 90 s was cancelled while bytes were still arriving. Fixed in deepseek-code `8dd97b1f` (idle time is now measured between provider body reads).

Evidence: replaying the exact recorded request bodies of #11 and #12 through this proxy with a client that has no timeout completed normally in 122.2 s and 119.5 s (1.66 / 1.64 MB, ~5,700 argument deltas, 21.7 KB of arguments) with **no gap longer than 5 s**. The original requests were cut ~90 s after content started (98.4 s / 93.5 s total).

The I1 investigation below remains accurate about the relay: no bytes were lost, no relay limit applies. Its earlier reading that the wait was on the upstream side reflected the proxy's state at the moment dcl disconnected, while the upstream was still streaming.

## Production evidence (2026-12-10)

Read-only comparison for dcl session `1bbf0a26-0b57-4de2-82b7-c29970559a49`, `POST /tools/codex/v1/responses`, `gpt-6.2-astra`:

| dcl | Proxy request ID | SSE bytes | Data events | Argument delta bytes | Proxy duration |
|---|---|---:|---:|---:|---:|
| 11 | 720767543137828864 | 1,247,812 | 4,622 | 16,916 | 98.364 s |
| 12 | 720767963885240320 | 1,207,774 | 4,488 | 16,625 | 93.510 s |

For each request, the three bodies were byte-for-byte equal: `requests.body.upstreamResponseBody` (before transformation), `responseBody` (before downstream write), and dcl's `.sse.txt`. Neither capture was truncated. Both ended on a blank line after a complete `response.function_call_arguments.delta`; neither had a terminal event. Thus neither a partial frame in the parser nor queued downstream bytes explain the missing suffix.

Both clients received HTTP 200. In both cases the service journal records client disconnect → upstream cancellation → interruption in `Http2Stream$FramingSource.read(Http2Stream.kt:398)` via `UpstreamLifecycle.java:79`, `CapturedResponseBody.java:23`, `SseFrameInputStream.java:36`, and `ProxyService.java:560`. Processed-frame counts match dcl exactly. The recorded 499 is the **final internal status**, not another status sent to the client. Neither was canceled by the proxy idle watchdog.

## Controlled tests

Used the installed fat JAR in a separate JVM on a free loopback port, separate working/data/auth directories, a synthetic Codex identity and `proxy.oauth.codex.api-base-url` pointed at loopback (`CredentialProviderService.java:79`). Generated 12,000 tiny padded argument deltas plus six framing/terminal events. Measurements exclude HTTP chunk framing.

| Upstream / client | Direct mock | Through proxy | Result |
|---|---:|---:|---|
| HTTP/1.1 chunked, full speed | 0.208 s | 1.069 s | Identical |
| HTTP/1.1 chunked, paced at 500 events/s | 24.010 s | 24.173 s | Identical |
| TLS/HTTP/2, origin silent for 92 s after event 4,622 | — | 92.952 s | Resumed, identical |

Every completed run delivered 3,178,125 bytes, 12,006 events, 46,505 argument bytes, `response.completed`, then clean HTTP EOF. SHA-256: `a0a1771fa8ee42381b7db6ee04a411f128b79a24ee03466adec9845584b8e6d3`. The H2 origin negotiated `h2`; the client measured a 91.943 s gap between lines. One minimized live POST asking for a ~30 KB tool argument received 401 before inference (zero SSE events). No credentials were retrieved to repeat it.

## Limits on this path

The installed JAR matches the local target byte-for-byte. Nested versions: java-openai **1.3.9**, aio-socket **1.0.8**, tio-boot/core/http-common/http-server/utils **2.1.8**, OkHttp **5.4.0**, Okio **3.17.0**. The first two match their checkout POMs; the tio checkout is **2.1.9** (`pom.xml:14`). For tio, the references below use the 2.1.8 release sources paired with the cached binaries, not an assumption that HEAD was deployed.

| Stage | Limit and source |
|---|---|
| Ingress | `LLMProxyAppConfig.java:116` → `ResponsesHandler.java:10` → `ProxyService.java:49`. 32 MiB request-body limit (`app.properties:3`), not an output limit. |
| Transport | `ProxyService.java:45,305–313`; `ManagementHttpService.java:29–34`: 20 s connect; no total/read deadline; direct client uses OkHttp's default 10 s request-write timeout, explicit proxy client sets write timeout to zero. `UniChatClient.java:72–81` executes the caller's raw call, not an aggregating SSE client. |
| Upstream timers/buffering | `UpstreamLifecycle.java:47–81`: 180 s for headers, then 300 s inactivity, checked every 100 ms; a positive body read refreshes activity. Okio segments 8 KiB; H2 initial max DATA frame 16 KiB, OkHttp client stream window 16 MiB (also observed in the H2 test). Segment/frame/window sizes are not body caps. |
| Parsing/observation | `ProxyService.java:374–399,557–560`; `SseFrameInputStream.java:31–52`: 16 MiB **per SSE frame**, reset at the blank line. No cumulative byte or event-count limit. The 4 MiB capture cap truncates diagnostic copies only (`ProxyService.java:174,579–586`; `CapturedResponseBody.java:23–32`). Hook history evicts past 64 chunks or 1 MiB (`ProxyService.java:569–577`); reasoning observation skips frames over 8 MiB (`ReasoningIssuerService.java:33,74`). Codex's 32 MiB aggregation guard is only for **nonstreaming** clients (`OAuthTransportService.java:199–207`). |
| Downstream | Virtual thread; no gzip. One HTTP chunk per forwarded frame, then a zero chunk on successful keep-alive (`ProxyService.java:459–475,600–631`; `SseEmitter.java:32`; `ChunkEncoder.java:12`). `ChunkedPacket.java:17` allocates exactly the encoded chunk size. `Tio.java:101,1064–1084` waits up to 10 s on each blocking send's completion latch. `ChannelContext.java:84` is an unbounded FIFO; `SendPacketTask.java:84–111,159–184` serializes writes, handles partial writes and retries a zero completion after 10 ms. |
| Socket | `AcceptCompletionHandler.java:70–73`: requested socket send/receive buffers 64 KiB each; `TioConfig.java:56`: inbound read buffer 8 KiB. Heartbeat disabled (startup log; `TioApplicationContext.java:233–236`). aio-socket: one pending write; would-block waits for `OP_WRITE`, not a byte threshold (`EnhanceAsynchronousSocketChannel.java:316–327,481–496`). |
| dcl | Before `8dd97b1f`: `stream_retry.rs:12,212–225` waited **90 s for the next decoded chunk**, and argument deltas produce no decoded chunk — the actual cause. After: 90 s between provider body reads. |

No relay/library fix or deployment is needed. Large tool calls are fine once dcl includes `8dd97b1f`.
