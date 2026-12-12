package nexus.io.llm.proxy.service;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import com.jfinal.kit.Kv;
import nexus.io.jfinal.aop.Aop;
import nexus.io.llm.proxy.model.Provider;
import nexus.io.llm.proxy.model.RequestRecord;
import nexus.io.model.exception.BusinessException;
import nexus.io.tio.boot.server.ChannelCloseHooks;
import nexus.io.tio.core.ChannelContext;
import nexus.io.tio.core.Tio;
import nexus.io.tio.http.common.HttpRequest;
import nexus.io.tio.utils.environment.EnvUtils;
import nexus.io.tio.utils.json.JsonUtils;
import nexus.io.tio.utils.validator.ParameterValidator;
import nexus.io.tio.websocket.common.Opcode;
import nexus.io.tio.websocket.common.WebSocketResponse;
import okhttp3.HttpUrl;
import okhttp3.Request;

public class ProxyWebSocketService {
  private final ConcurrentHashMap<ChannelContext, Session> sessions = new ConcurrentHashMap<>();
  private final long idleNanos = TimeUnit.SECONDS.toNanos(Math.max(1, EnvUtils.getInt("proxy.websocket.idle-timeout-seconds", 600)));

  public ProxyWebSocketService() {
    Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("proxy-websocket-cleanup").factory())
        .scheduleWithFixedDelay(() -> sessions.values().forEach(Session::checkIdle), 1, 1, TimeUnit.SECONDS);
  }

  public void opened(HttpRequest request, ChannelContext channel) {
    Session session = new Session(request, channel);
    sessions.put(channel, session);
    ChannelCloseHooks.add(channel, () -> close(channel));
    if (UpstreamLifecycle.disconnected(channel)) { close(channel); return; }
    if (session.realtime) { session.submit(() -> session.start(Kv.create(), null)); }
  }

  public void text(ChannelContext channel, String text) {
    Session session = sessions.get(channel);
    if (session != null) {
      session.lastActivity = System.nanoTime();
      session.submit(() -> session.start(ProxyJson.parse(text), text));
    }
  }

  public void bytes(ChannelContext channel, byte[] bytes) {
    Session session = sessions.get(channel);
    if (session != null) {
      session.lastActivity = System.nanoTime();
      session.submit(() -> {
        if (session.upstream != null) { session.upstream.send(bytes); }
        else { session.error(400, "invalid_request_error", "WebSocket is not ready", null); }
      });
    }
  }

  public void close(ChannelContext channel) {
    Session session = sessions.remove(channel);
    if (session == null) { return; }
    // Do not queue cancellation behind a slow write, a handshake or a credential refresh.
    session.closed = true;
    WebSocketUpstream socket = session.upstream;
    if (socket != null) { socket.cancel(); }
    session.worker.execute(() -> session.finish(499, "Client disconnected"));
    session.worker.shutdown();
  }

  @FunctionalInterface private interface Work { void run() throws Exception; }

  /** Only the virtual worker mutates turn state. No session lock spans I/O or a plugin call. */
  private final class Session implements WebSocketUpstream.Listener {
    final ChannelContext channel;
    final HttpRequest request;
    final boolean realtime;
    final String tool;
    final ExecutorService worker = Executors.newSingleThreadExecutor(Thread.ofVirtual().name("ws-session-", 0).factory());
    final Set<String> responseIds = new HashSet<>();
    final int captureLimit = EnvUtils.getInt("proxy.capture.max-bytes", 4194304);
    volatile WebSocketUpstream upstream;
    volatile long lastActivity = System.nanoTime();
    volatile boolean closed;
    Provider provider;
    String requestedModel;
    Kv requestHeaders = Kv.create();
    Kv responseHeaders = Kv.create();
    RequestRecord record;
    CredentialRetryState retry;
    Kv pending;
    Utf8Capture capture;
    boolean refreshed;

    Session(HttpRequest request, ChannelContext channel) {
      this.channel = channel;
      this.request = request;
      realtime = request.getRequestURI().contains("realtime");
      tool = Aop.get(ToolScopeService.class).tool(request);
    }

    void submit(Work work) {
      if (closed) { return; }
      try {
        worker.execute(() -> {
          if (closed) { return; }
          try {
            work.run();
          } catch (BusinessException e) {
            reject(e.getStatus(), "Request rejected");
          } catch (Exception e) {
            reject(502, "WebSocket request processing failed");
          }
        });
      } catch (RejectedExecutionException stopped) {
        if (!closed) { throw stopped; }
      }
    }

    void checkIdle() {
      if (System.nanoTime() - lastActivity < idleNanos) { return; }
      submit(() -> {
        if (System.nanoTime() - lastActivity < idleNanos) { return; }
        if (record != null) { finish(504, "Upstream WebSocket idle timeout"); }
        close(channel);
        byte[] reason = "Idle timeout".getBytes(StandardCharsets.UTF_8);
        WebSocketResponse frame = WebSocketResponse.fromBytes(ByteBuffer.allocate(2 + reason.length).putShort((short) 1001).put(reason).array());
        frame.setWsOpcode(Opcode.CLOSE);
        frame.setKeepConnection(false);
        if (!Tio.send(channel, frame)) { Tio.remove(channel, "WebSocket idle"); }
      });
    }

    void start(Kv input, String original) throws Exception {
      boolean create = "response.create".equals(input.getStr("type"));
      if (create && record != null) {
        error(409, "response_in_progress", "A response is already in progress", null);
        return;
      }
      if (realtime && original != null && !create && upstream != null) {
        upstream.send(original);
        return;
      }
      if (!realtime && !create) {
        error(400, "invalid_request_error", "Expected response.create", null);
        return;
      }
      String previous = ProxyJson.text(input, "previous_response_id", null);
      if (upstream != null && !upstream.reusable()) { detach(); }
      if (previous != null && (upstream == null || !responseIds.contains(previous))) {
        missingPrevious();
        return;
      }
      String fallback = request.getParam("model");
      if (fallback == null || fallback.isBlank()) { fallback = requestedModel; }
      Kv nested = ProxyJson.object(input.get("response"));
      String model = ProxyJson.text(input, "model", ProxyJson.text(nested, "model", fallback));
      requestedModel = ParameterValidator.text(model, "model", 256);
      retry = new CredentialRetryState();
      retry.tool = tool;
      refreshed = false;
      String resolved = upstream == null ? null : Aop.get(ModelRoutingService.class).resolve(provider, requestedModel, tool);
      if (previous != null && resolved == null) { missingPrevious(); return; }
      if (resolved == null || (previous == null && !Aop.get(RoutingService.class).available(provider, resolved))) {
        detach();
        SettingsService.Selection selection = Aop.get(SettingsService.class).select(requestedModel, "responses", null, null,
            request.getHeader("x-session-id"), Set.of(), tool);
        provider = selection.provider();
        resolved = selection.model();
      }
      if (create) { begin(input, original, previous != null); }
      attempt(resolved);
    }

    void begin(Kv input, String original, boolean incremental) {
      pending = input;
      record = new RequestRecord();
      record.id = retry.requestId;
      record.timestamp = retry.startedAt;
      record.method = "WEBSOCKET";
      record.transport = "websocket";
      record.incremental = incremental;
      record.path = request.getRequestURI();
      record.protocol = "responses";
      record.requestedModel = requestedModel;
      record.reasoningEffort = ReasoningEffortService.extract(input);
      record.stream = true;
      record.apiKeyName = String.valueOf(request.getLocalAttribute("proxy.identity"));
      record.source = request.getHeader("user-agent");
      record.requestHeaders = HeaderService.redact(request.getHeaders());
      if (Aop.get(SettingsService.class).snapshot().captureBodies) {
        capture = new Utf8Capture();
        String body = Aop.get(RequestImageService.class).externalize(original);
        record.requestBody = Utf8Capture.prefix(body, captureLimit);
        record.requestTruncated = record.requestBody.length() < body.length();
      }
    }

    void attempt(String model) throws Exception {
      while (!closed) {
        ParameterValidator.require("responses".equals(provider.protocol) || "openai".equals(provider.protocol),
            "WebSocket provider must support the Responses protocol");
        if (record != null) {
          record.provider = provider.name;
          record.model = model;
        }
        int status = upstream == null ? connect(model) : 101;
        if (closed) { return; }
        if (record != null) {
          record.upstreamRequestHeaders = requestHeaders;
          record.upstreamResponseHeaders = record.responseHeaders = responseHeaders;
        }
        if (status == 101) {
          if (pending != null) {
            if (pending.containsKey("response")) {
              pending.set("response", ProxyJson.object(pending.get("response")).set("model", model));
            } else { pending.set("model", model); }
            String payload = JsonUtils.toJsonWithLongAsNumber(pending);
            if (capture != null) {
              record.upstreamRequestBody = Utf8Capture.prefix(Aop.get(RequestImageService.class).externalize(payload), captureLimit);
            }
            upstream.send(payload);
          }
          return;
        }
        String retryAfter = responseHeaders.getStr("retry-after");
        detach();
        if (status == 401 && refresh()) { continue; }
        if (!advance(status, retryAfter)) {
          String message = "Upstream WebSocket handshake failed";
          finish(status, message);
          error(status, "upstream_handshake_failed", message, retryAfter);
          return;
        }
        model = retry.next.model();
      }
    }

    int connect(String model) throws Exception {
      String url = provider.baseUrl + (realtime ? "/realtime" : "/responses");
      if (realtime) { url = HttpUrl.get(url).newBuilder().addQueryParameter("model", model).build().toString(); }
      Request.Builder builder = new Request.Builder().url(url);
      request.getHeaders().forEach((key, value) -> {
        if (!HeaderService.transport(key) && !HeaderService.secret(key)) { builder.header(key, value); }
      });
      if (provider.apiKey != null) { builder.header("Authorization", "Bearer " + provider.apiKey); }
      provider.headers.forEach((name, value) -> {
        String configured = value.toString();
        String actual = configured.startsWith("$") ? request.getHeader(configured.substring(1)) : configured;
        if (actual != null) { builder.header(name.toString(), actual); }
      });
      Aop.get(OAuthTransportService.class).websocketHeaders(provider, builder, realtime);
      Request outbound = builder.build();
      requestHeaders = HeaderService.redact(outbound.headers().toMultimap());
      responseHeaders = Kv.create();
      String proxy = ProxyJson.text(provider.metadata, "proxy_url", ProxyJson.text(provider.metadata, "proxy-url",
          Aop.get(ManagementHttpService.class).configuredProxy()));
      upstream = new WebSocketUpstream(outbound, proxy, this);
      if (closed) { detach(); return 499; }
      WebSocketUpstream.Handshake result = upstream.awaitHandshake();
      responseHeaders = result.headers();
      return result.status();
    }

    boolean refresh() {
      if (refreshed || provider.credentialName == null || closed) { return false; }
      refreshed = true;
      try {
        CredentialService credentials = Aop.get(CredentialService.class);
        provider.metadata = credentials.refreshed(provider.credentialName, true);
        provider.apiKey = credentials.accessToken(provider.metadata);
        return true;
      } catch (Exception ignored) {
        return false; // Preserve the original 401, not the refresh endpoint's failure.
      }
    }

    boolean advance(int status, String retryAfter) {
      if (record == null || !CredentialRetryState.retryable(status)) { return false; }
      Aop.get(RoutingService.class).result(provider, record.model, status, retryAfter);
      if (realtime || record.incremental || pending == null || (status != 429 && status < 500)) { return false; }
      if (!retry.advance(provider, requestedModel, "responses", null, request.getHeader("x-session-id"))) { return false; }
      detach();
      provider = retry.next.provider();
      refreshed = false;
      return true;
    }

    @Override public void received(WebSocketUpstream source, byte[] payload, boolean binary) {
      submit(() -> {
        if (source != upstream) { return; }
        try {
          if (record != null) { lastActivity = System.nanoTime(); }
          if (binary) { pending = null; }
          if (!binary && !observe(payload)) { return; }
          // Backpressure only this virtual worker. The close hook can still cancel the socket immediately.
          WebSocketResponse frame = binary ? WebSocketResponse.fromBytes(payload) : new WebSocketResponse(payload);
          if (!closed && !Tio.bSend(channel, frame)) { close(channel); Tio.remove(channel, "WebSocket write failed"); }
        } finally {
          if (source == upstream && !closed) { source.resume(); }
        }
      });
    }

    boolean observe(byte[] payload) throws Exception {
      String message = new String(payload, StandardCharsets.UTF_8);
      Kv event = ProxyJson.parse(message);
      String type = event.getStr("type");
      Kv response = ProxyJson.object(event.get("response"));
      Kv error = ProxyJson.object(event.get("error"));
      if (error.isEmpty()) { error = ProxyJson.object(response.get("error")); }
      boolean failed = "error".equals(type) || "response.failed".equals(type);
      boolean expired = "websocket_connection_limit_reached".equals(error.getStr("code"));
      if (expired) { detach(); }
      if (record == null) { return true; }
      int status = (int) ProxyJson.number(event, "status", ProxyJson.number(event, "status_code",
          ProxyJson.number(error, "status", ProxyJson.number(error, "status_code", 502))));
      if (failed && !expired) {
        if (status == 401 && !realtime && pending != null && !record.incremental && refresh()) {
          detach();
          attempt(record.model);
          return false;
        }
        String after = retryAfter(error);
        if (after == null) { after = retryAfter(event); }
        if (advance(status, after)) {
          attempt(retry.next.model());
          return false;
        }
      }
      pending = null; // No replay after any event has been delivered.
      if (record.firstByteMs == 0) { record.firstByteMs = Math.max(1, System.currentTimeMillis() - record.timestamp); }
      if (capture != null && !record.responseTruncated) {
        byte[] line = ("data: " + message + "\n\n").getBytes(StandardCharsets.UTF_8);
        int keep = Math.min(line.length, Math.max(0, captureLimit - capture.size()));
        capture.write(line, 0, keep);
        record.responseTruncated = keep < line.length;
      }
      Aop.get(ProtocolFormatService.class).usage(record, message);
      for (NativePlugin plugin : Aop.get(PluginService.class).enabled("websocket_response_observer")) {
        plugin.call("websocket.response_event", Kv.create().set("RequestID", record.id).set("TraceID", record.id).set("SourceFormat", "openai-response")
            .set("Model", record.model).set("RequestedModel", requestedModel).set("Provider", provider.upstreamType).set("AuthID", provider.credentialName)
            .set("EventType", type).set("Payload", PluginHostCallbacks.encode(payload)).set("Metadata", Kv.create()));
      }
      if (failed) {
        finish(status, ProxyJson.text(error, "message", "Upstream WebSocket response failed"));
      } else if ("response.completed".equals(type) || "response.done".equals(type) || "response.incomplete".equals(type)) {
        String id = response.getStr("id");
        if (id != null) { responseIds.add(id); }
        finish(200, null);
      }
      return true;
    }

    @Override public void lost(WebSocketUpstream source) {
      submit(() -> {
        if (source != upstream) { return; }
        detach();
        if (record != null || realtime) { reject(502, "Upstream WebSocket closed"); }
      });
    }

    void detach() {
      WebSocketUpstream socket = upstream;
      upstream = null;
      responseIds.clear();
      if (socket != null) { socket.cancel(); }
    }

    void finish(int status, String message) {
      if (record == null) { return; }
      RequestRecord done = record;
      record = null;
      pending = null;
      done.error = message;
      done.status = status;
      done.responseBody = done.upstreamResponseBody = capture == null || capture.size() == 0 ? null : capture.utf8();
      capture = null;
      lastActivity = System.nanoTime();
      Aop.get(ProxyService.class).finish(done, provider, Aop.get(SettingsService.class).snapshot());
    }

    void reject(int status, String message) {
      detach();
      finish(closed ? 499 : status, message);
      error(status, "websocket_error", message, null);
    }

    void missingPrevious() {
      error(400, "previous_response_not_found", "Previous response is not on this connection; resend full input", null);
    }

    String retryAfter(Kv event) {
      Kv headers = ProxyJson.object(event.get("headers"));
      for (Object key : headers.keySet()) {
        if ("retry-after".equalsIgnoreCase(key.toString())) { return ProxyJson.text(headers, key.toString(), null); }
      }
      return null;
    }

    void error(int status, String code, String message, String after) {
      if (closed) { return; }
      Kv detail = Kv.create().set("type", status == 400 ? "invalid_request_error" : "server_error").set("code", code).set("message", message);
      Kv event = Kv.create().set("type", "error").set("status", status).set("error", detail);
      if (after != null) { event.set("headers", Kv.create().set("retry-after", after)); }
      WebSocketResponse frame = WebSocketResponse.fromText(JsonUtils.toJsonWithLongAsNumber(event), "UTF-8");
      if (realtime) { frame.setKeepConnection(false); }
      if (!Tio.send(channel, frame)) { close(channel); }
    }
  }
}
