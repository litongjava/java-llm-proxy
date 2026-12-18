package nexus.io.llm.proxy.service;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import com.alibaba.fastjson2.JSONException;
import com.alibaba.fastjson2.util.IOUtils;
import com.jfinal.kit.Kv;
import nexus.io.jfinal.aop.Aop;
import nexus.io.llm.proxy.model.Provider;
import nexus.io.llm.proxy.model.ProxySettings;
import nexus.io.llm.proxy.model.RequestRecord;
import nexus.io.model.exception.BusinessException;
import nexus.io.model.exception.ParameterValidationException;
import nexus.io.tio.boot.server.ChannelCloseHooks;
import nexus.io.tio.core.ChannelContext;
import nexus.io.tio.core.Tio;
import nexus.io.tio.http.common.HttpRequest;
import nexus.io.tio.utils.environment.EnvUtils;
import nexus.io.tio.utils.json.Json;
import nexus.io.tio.utils.json.JsonUtils;
import nexus.io.tio.utils.validator.ParameterValidator;
import nexus.io.tio.websocket.common.Opcode;
import nexus.io.tio.websocket.common.WebSocketResponse;
import okhttp3.HttpUrl;
import okhttp3.Request;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class ProxyWebSocketService {
  private static final Logger LOG = LoggerFactory.getLogger(ProxyWebSocketService.class);
  private static final ResponsesWebSocketSupport SUPPORT = ResponsesWebSocketSupport.INSTANCE;
  private static final long FIRST_EVENT_NANOS = TimeUnit.SECONDS.toNanos(5);
  private static final long LARGE_REQUEST_BYTES = Runtime.getRuntime().maxMemory() / 16;
  private final ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(1,
      Thread.ofPlatform().daemon().name("proxy-websocket-cleanup").factory());
  private final ConcurrentHashMap<ChannelContext, Session> sessions = new ConcurrentHashMap<>();
  private final Semaphore largeRequests = new Semaphore(1, true);
  private final long idleNanos = TimeUnit.SECONDS.toNanos(Math.max(1, EnvUtils.getInt("proxy.websocket.idle-timeout-seconds", 600)));

  public ProxyWebSocketService() {
    timer.setRemoveOnCancelPolicy(true);
    timer.scheduleWithFixedDelay(() -> sessions.values().forEach(Session::checkIdle), 1, 1, TimeUnit.SECONDS);
  }

  public void opened(HttpRequest request, ChannelContext channel) {
    Session session = new Session(request, channel);
    sessions.put(channel, session);
    ChannelCloseHooks.add(channel, () -> close(channel));
    if (UpstreamLifecycle.disconnected(channel)) { close(channel); return; }
    if (session.realtime) { session.submit(() -> session.start(Kv.create(), null, null, 0)); }
  }

  public void text(ChannelContext channel, String text) {
    text(channel, text, null);
  }

  public void textFrame(ChannelContext channel, byte[] body) {
    if (body.length <= BodyCapture.INLINE) text(channel, new String(body, StandardCharsets.UTF_8));
    else text(channel, null, body);
  }

  private void text(ChannelContext channel, String text, byte[] body) {
    Session session = sessions.get(channel);
    if (session != null) {
      session.lastActivity = System.nanoTime();
      session.submit(() -> {
        byte[] utf8 = body != null && !session.realtime && RequestImageService.plainUtf8(body) ? body : null;
        String original = body != null && utf8 == null ? new String(body, StandardCharsets.UTF_8) : text;
        // Bound the wait on another worker's conversion and packing, not on its upstream response.
        boolean stagger = utf8 != null && utf8.length >= LARGE_REQUEST_BYTES
            && !IOUtils.isNonSlashASCII(utf8, 0, utf8.length) && largeRequests.tryAcquire(1, TimeUnit.SECONDS);
        try {
          if (session.closed) return;
          Kv input;
          try {
            input = utf8 == null ? ProxyJson.parse(original) : ProxyJson.parseBytes(utf8);
          } catch (JSONException | IllegalArgumentException invalid) {
            session.error(400, "invalid_request_error", "Invalid JSON body", null);
            return;
          }
          session.start(input, original, utf8, body == null ? 0 : body.length);
        } finally {
          if (stagger) {
            var packing = session.capture == null ? null : session.capture.packing;
            if (packing == null) largeRequests.release();
            else packing.whenComplete((ignored, failure) -> largeRequests.release());
          }
        }
      });
    }
  }

  public void bytes(ChannelContext channel, byte[] bytes) {
    Session session = sessions.get(channel);
    if (session != null) {
      session.lastActivity = System.nanoTime();
      session.submit(() -> {
        if (!session.realtime) { session.error(400, "invalid_request_error", "Expected a text message", null); }
        else if (session.upstream != null) { session.upstream.send(bytes); }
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
    session.worker.execute(() -> {
      session.detach();
      session.finish(499, "Client disconnected");
    });
    session.worker.shutdown();
  }

  @FunctionalInterface private interface Work { void run() throws Exception; }
  private record Prelude(String type, byte[] data) {}

  static final class EventCapture implements AutoCloseable {
    private static final byte[] DATA = "data: ".getBytes(StandardCharsets.UTF_8);
    private static final byte[] END = "\n\n".getBytes(StandardCharsets.UTF_8);
    private final BodyCapture downstream = new BodyCapture();
    private BodyCapture upstream;
    byte[] incoming;
    private String[] outgoing;
    private CompletableFuture<Void> packing;
    private boolean empty = true;

    void prepared(RequestRecord record, String[] parts) {
      outgoing = parts;
      // Release large raw frames while the handshake is in flight. Even a rejection stores this attempt.
      if (incoming != null && incoming.length >= LARGE_REQUEST_BYTES) pack(record);
    }

    void pack(RequestRecord record) {
      if (outgoing == null) return;
      awaitPacking();
      String[] parts = outgoing;
      outgoing = null;
      byte[] utf8 = incoming;
      incoming = null;
      if (utf8 == null && parts.length == 1 && parts[0].length() <= BodyCapture.INLINE
          && (record.requestBody == null || record.requestBody.length() <= BodyCapture.INLINE)) {
        RequestBodies.stage(record, parts);
      } else {
        // Only the request body fields belong to this job. Join before retry replacement or persistence,
        // not before processing the first upstream event or cancelling the socket.
        packing = CompletableFuture.runAsync(() -> RequestBodies.stage(record, parts, utf8), Thread::startVirtualThread);
      }
    }

    private void awaitPacking() {
      if (packing != null) {
        packing.join();
        packing = null;
      }
    }

    void write(byte[] original, byte[] delivered) {
      empty = false;
      if (original != delivered && upstream == null) upstream = downstream.fork();
      if (upstream != null) upstream.writeFrame(DATA, original, END);
      downstream.writeFrame(DATA, delivered, END);
    }

    void finish(RequestRecord record) {
      awaitPacking();
      // A rejected or cancelled handshake still has a prepared request.
      if (outgoing != null || incoming != null) RequestBodies.stage(record, outgoing, incoming);
      if (empty) return;
      if (upstream == null) downstream.finish(record, "responseBody", "upstreamResponseBody");
      else {
        upstream.finish(record, "upstreamResponseBody");
        downstream.finish(record, "responseBody");
      }
    }

    @Override public void close() {
      downstream.close();
      if (upstream != null) upstream.close();
    }
  }

  /** Only the virtual worker mutates turn state. No session lock spans I/O or a plugin call. */
  private final class Session implements WebSocketUpstream.Listener {
    final ChannelContext channel;
    final HttpRequest request;
    final boolean realtime;
    final String tool;
    final ExecutorService worker = Executors.newSingleThreadExecutor(Thread.ofVirtual().name("ws-session-", 0).factory());
    final Map<String, String> responseIds = new HashMap<>();
    final ArrayDeque<Prelude> prelude = new ArrayDeque<>();
    final int maxMessageSize = EnvUtils.getInt("server.websocket.max-message-size", 33554432);
    long preludeBytes;
    volatile WebSocketUpstream upstream;
    final long opened = System.nanoTime();
    volatile long lastActivity = opened;
    volatile boolean closed;
    Provider provider;
    ProxySettings settings;
    SettingsService.Selection selection;
    PluginHookService.Route route;
    String sessionId;
    String issuerSession;
    String socketProxy;
    ResponsesWebSocketSupport.Endpoint endpoint;
    ScheduledFuture<?> firstEvent;
    ResponsesWebSocketSupport.ColdTurn coldTurn;
    String requestedModel;
    Kv requestHeaders = Kv.create();
    Kv responseHeaders = Kv.create();
    RequestRecord record;
    CredentialRetryState retry;
    Kv pending;
    EventCapture capture;
    String issuer;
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
          } catch (ParameterValidationException e) {
            reject(400, "invalid_request_error", e.getMessage());
          } catch (BusinessException e) {
            reject(e.getStatus(), e.getCode() == null ? "websocket_error" : e.getCode(), e.getMessage());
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
        if (record != null && pending != null && !realtime) { unsupported("first_event_timeout", true); return; }
        if (record != null) { finish(504, "Upstream WebSocket idle timeout"); }
        close(channel);
        byte[] reason = "Idle timeout".getBytes(StandardCharsets.UTF_8);
        WebSocketResponse frame = WebSocketResponse.fromBytes(ByteBuffer.allocate(2 + reason.length).putShort((short) 1001).put(reason).array());
        frame.setWsOpcode(Opcode.CLOSE);
        frame.setKeepConnection(false);
        if (!Tio.send(channel, frame)) { Tio.remove(channel, "WebSocket idle"); }
      });
    }

    void start(Kv input, String original, byte[] utf8, int frameBytes) throws Exception {
      boolean create = "response.create".equals(input.getStr("type"));
      if (!realtime && "response.cancel".equals(input.getStr("type")) && record != null) {
        reject(499, "response_cancelled", "Response cancelled");
        return;
      }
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
      Kv nested = ProxyJson.object(input.get("response"));
      String nestedPrevious = ProxyJson.text(nested, "previous_response_id", null);
      String previous = ProxyJson.text(input, "previous_response_id", nestedPrevious);
      if (nestedPrevious != null && !nestedPrevious.equals(previous)) { missingPrevious(); return; }
      if (upstream != null && !upstream.reusable()) { detach(); }
      if (previous != null && (upstream == null || !responseIds.containsKey(previous))) {
        missingPrevious();
        return;
      }
      String fallback = request.getParam("model");
      if (fallback == null || fallback.isBlank()) { fallback = requestedModel; }
      String model = ProxyJson.text(input, "model", ProxyJson.text(nested, "model", fallback));
      requestedModel = ParameterValidator.text(model, "model", 256);
      settings = Aop.get(SettingsService.class).snapshot();
      if (!settings.sensitiveWords.isEmpty()) { ProxyService.checkBody(settings, JsonUtils.toJsonWithLongAsNumber(input)); }
      sessionId = ProxyService.session(request, input);
      issuerSession = ProxyService.issuerSession(request, sessionId);
      boolean first = retry == null;
      retry = new CredentialRetryState();
      retry.tool = tool;
      refreshed = false;
      if (upstream == null || !realtime) {
        route = realtime ? new PluginHookService.Route(null, requestedModel, null)
            : Aop.get(PluginHookService.class).route(request, input, "responses", requestedModel, true);
        select(route.executor() == null
            ? Aop.get(SettingsService.class).select(route.model(), "responses", route.provider(), null, sessionId,
                Set.of(), tool, upstream == null ? null : provider.id)
            : new SettingsService.Selection(route.executor(), route.model(), null));
      }
      if (previous != null && !selection.model().equals(responseIds.get(previous))) {
        missingPrevious();
        return;
      }
      if (create) { begin(input, original, utf8, previous != null); }
      coldTurn = first && !realtime && previous == null && upstream == null
          ? ResponsesWebSocketSupport.coldTurn(request, issuerSession, requestedModel, provider.id, selection.model(), frameBytes) : null;
      attempt();
    }

    void select(SettingsService.Selection next) {
      Provider resolved = realtime ? next.provider() : ProxyService.resolve(next.provider(), "responses", "/responses");
      String proxy = ProxyService.proxyUrl(resolved);
      if (upstream != null && (!Objects.equals(provider.id, resolved.id) || !Objects.equals(provider.apiKey, resolved.apiKey)
          || !Objects.equals(provider.baseUrl, resolved.baseUrl) || !Objects.equals(provider.headers, resolved.headers)
          || !Objects.equals(socketProxy, proxy))) { detach(); }
      selection = next;
      provider = resolved;
      socketProxy = proxy;
      endpoint = ResponsesWebSocketSupport.cacheKey(provider, next.model());
    }

    void begin(Kv input, String original, byte[] utf8, boolean incremental) {
      pending = input;
      record = new RequestRecord();
      record.id = retry.requestId;
      record.timestamp = retry.startedAt;
      record.method = "WEBSOCKET";
      record.transport = "websocket";
      record.upstreamTransport = "websocket";
      record.incremental = incremental;
      record.path = request.getRequestURI();
      record.protocol = "responses";
      record.requestedModel = requestedModel;
      record.reasoningEffort = ReasoningEffortService.extract(input);
      record.stream = true;
      record.apiKeyName = String.valueOf(request.getLocalAttribute("proxy.identity"));
      record.source = request.getHeader("user-agent");
      record.requestHeaders = HeaderService.redact(request.getHeaders());
      if (settings.captureBodies) {
        capture = new EventCapture();
        capture.incoming = utf8;
        record.requestBody = original;
      }
    }

    void attempt() throws Exception {
      if (closed) { return; }
      String model = selection.model();
      if (record != null) {
        record.provider = provider.name;
        record.model = model;
      }
      if (!realtime) {
        if (refreshed || retry.next != null) { coldTurn = null; }
        if (route.executor() != null) { unsupported("http_executor", false); return; }
        if (!"responses".equals(provider.protocol)) { unsupported("non_responses", false); return; }
        if ("http".equals(provider.metadata.get("responses-transport"))) { unsupported("configured_http", false); return; }
        String cached = SUPPORT.unsupported(endpoint);
        if (cached != null && !record.incremental) { unsupported("cached_" + cached, false); return; }
        if (coldTurn != null && SUPPORT.skipProbe(coldTurn)) { unsupported("session_first_event_timeout", false); return; }
      } else {
        ParameterValidator.require("responses".equals(provider.protocol) || "openai".equals(provider.protocol),
            "Realtime requires an OpenAI provider");
      }
      String[] payload = pending == null ? null : payload(model);
      long now = System.nanoTime();
      long deadline = now + FIRST_EVENT_NANOS;
      // DCL's 5250 ms clock already includes its upload. Don't start a fresh five seconds after a large create.
      if (coldTurn != null) { deadline -= Math.min(now - opened, TimeUnit.SECONDS.toNanos(1)); }
      if (upstream != null) {
        if (!realtime) { watchFirstEvent(deadline); }
        connected(new WebSocketUpstream.Handshake(101, responseHeaders, ""), payload);
        return;
      }
      // Register before connecting so the handshake and subsequent frames enter the worker in wire order.
      // Leave the worker free for response.cancel and concurrent creates during a slow Responses upgrade.
      CompletableFuture<WebSocketUpstream.Handshake> handshake = new CompletableFuture<>();
      RequestRecord turn = record;
      if (!realtime) {
        handshake.thenAccept(result -> submit(() -> { if (turn == record) { connected(result, payload); } }));
      }
      try {
        connect(model, handshake);
      } catch (Exception failure) {
        if (realtime) { throw failure; }
        unsupported("connect_failed", true);
        return;
      }
      if (closed) { detach(); return; }
      if (realtime) { connected(handshake.get(35, TimeUnit.SECONDS), payload); }
      else { watchFirstEvent(deadline); }
    }

    void connected(WebSocketUpstream.Handshake result, String[] payload) throws Exception {
      if (closed) { return; }
      int status = result.status();
      responseHeaders = result.headers();
      if (record != null) {
        record.upstreamRequestHeaders = requestHeaders;
        record.upstreamResponseHeaders = record.responseHeaders = responseHeaders;
      }
      if (status == 101) {
        if (payload != null) {
          upstream.send(payload);
          if (capture != null) capture.pack(record);
        }
        return;
      }
      String retryAfter = responseHeaders.getStr("retry-after");
      if (!realtime && !ResponsesWebSocketSupport.accountError(status)) {
        Kv detail = ResponsesWebSocketSupport.handshakeError(result.body());
        if (ResponsesWebSocketSupport.modelError(detail)) {
          String message = ProxyJson.text(detail, "message", "Upstream rejected model");
          reject(status, ProxyJson.text(detail, "code", "model_not_found"), message);
        } else { unsupported("upgrade_" + status, true); }
        return;
      }
      detach();
      if ((status == 401 && refresh()) || advance(status, retryAfter)) { attempt(); return; }
      String message = "Upstream WebSocket handshake failed";
      finish(status, message);
      error(status, "upstream_handshake_failed", message, retryAfter);
    }

    String[] payload(String model) throws Exception {
      Kv outgoing = ProxyJson.object(pending);
      if (realtime) {
        outgoing.set("response", ProxyJson.object(outgoing.get("response")).set("model", model));
      } else {
        boolean codex = ResponsesWebSocketSupport.codexAccount(provider);
        boolean nested = outgoing.get("response") instanceof Map<?, ?>;
        if (nested) {
          Kv response = ProxyJson.object(outgoing.remove("response"));
          if (codex) { outgoing = response; }
          else { outgoing.putAll(response); }
        }
        Object previous = outgoing.get("previous_response_id");
        // The original Codex socket accepts the signed input window verbatim, even after restart.
        ReasoningIssuerService issuers = Aop.get(ReasoningIssuerService.class);
        issuer = issuers.issuer(provider, model);
        if (!codex || ReasoningIssuerService.STRIP.equals(issuers.mode(provider))) {
          issuers.filter(outgoing, "responses", issuerSession, provider, model);
        }
        outgoing = Aop.get(PluginHookService.class).transformRequest(outgoing, "responses", "responses", model, true);
        outgoing = ProxyService.adapt(request, outgoing, settings, selection, provider, record, "/responses", tool, sessionId);
        if (!codex) { outgoing.remove("stream"); }
        // A payload rule must never turn a delta into a standalone request.
        if (previous != null) { outgoing.set("previous_response_id", previous); }
        else { outgoing.remove("previous_response_id"); }
        record.reasoningEffort = ReasoningEffortService.forRecord(outgoing, record.reasoningEffort);
        if (codex && nested) { outgoing = ProxyJson.object(pending).set("response", outgoing); }
        outgoing.set("type", "response.create");
      }
      String[] payload = Json.getJson().toJsonParts(outgoing, false);
      if (capture != null) capture.prepared(record, payload);
      return payload;
    }

    void watchFirstEvent(long deadline) {
      WebSocketUpstream source = upstream;
      RequestRecord turn = record;
      firstEvent = timer.schedule(() -> submit(() -> {
        if (source == upstream && turn == record && pending != null) {
          unsupported(source.upgrading() ? "upgrade_timeout" : "first_event_timeout", true);
        }
      }), deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
    }

    void connect(String model, CompletableFuture<WebSocketUpstream.Handshake> handshake) throws Exception {
      String url = UpstreamUrlService.endpoint(provider.baseUrl, provider.protocol, realtime ? "/realtime" : "/responses");
      if (realtime) { url = HttpUrl.get(url).newBuilder().addQueryParameter("model", model).build().toString(); }
      Request.Builder builder = new Request.Builder().url(url);
      ProxyService.headers(request, okhttp3.Headers.of(request.getHeaders()), builder, provider);
      Aop.get(OAuthTransportService.class).websocketHeaders(provider, builder, realtime);
      Request outbound = builder.build();
      requestHeaders = HeaderService.redact(outbound.headers().toMultimap());
      responseHeaders = Kv.create();
      upstream = new WebSocketUpstream(outbound, socketProxy, !realtime, maxMessageSize, this, handshake);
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
      if (!retry.advance(provider, route.model(), "responses", route.provider(), sessionId)) { return false; }
      Provider candidate = ProxyService.resolve(retry.next.provider(), "responses", "/responses");
      if (!"responses".equals(candidate.protocol) || "http".equals(candidate.metadata.get("responses-transport"))
          || SUPPORT.unsupported(ResponsesWebSocketSupport.cacheKey(candidate, retry.next.model())) != null) {
        return false; // Never disguise an account error as lack of WebSocket support.
      }
      detach();
      select(retry.next);
      refreshed = false;
      return true;
    }

    @Override public void received(WebSocketUpstream source, byte[] payload, boolean binary) {
      submit(() -> {
        if (source != upstream) { return; }
        try {
          if (record != null) { lastActivity = System.nanoTime(); }
          byte[] data = payload;
          if (binary) {
            if (!realtime) { protocolError(); return; }
            pending = null;
          } else {
            Kv event;
            if (data.length == 0) { protocolError(); return; }
            try { event = EventEnvelope.read(data); }
            catch (RuntimeException invalid) { protocolError(); return; }
            // Inspect gateway error envelopes without reserializing the client's frame.
            String type = !event.containsKey("type") && event.get("error") != null ? "error" : ProxyJson.text(event, "type", "");
            if (!realtime && pending != null && !accept(type, data)) { return; }
            if (!realtime && record != null && "error".equals(type) && OpenCodeGoService.supports(provider, "/responses")) {
              data = OpenCodeGoService.modelError(event, data, record.model);
            }
            if (!observe(type, event, payload, data)) { return; }
          }
          relay(binary ? WebSocketResponse.fromBytes(data) : new WebSocketResponse(data));
        } finally {
          if (source == upstream && !closed) { source.resume(); }
        }
      });
    }

    // Run only while waiting for a turn. After acceptance even a new vendor event passes straight through.
    boolean accept(String type, byte[] data) throws Exception {
      if (!ResponsesWebSocketSupport.startsTurn(type)) {
        // Bound storage including per-frame overhead. A resource limit must never authorize a replay.
        preludeBytes += data.length + 64L;
        if (preludeBytes > maxMessageSize) { reject(413, "BODY_LIMIT", "WebSocket prelude is too large"); }
        else { prelude.addLast(new Prelude(type, data)); }
        return false;
      }
      stopWatch();
      if (!"error".equals(type) && !"response.failed".equals(type)) { SUPPORT.observed(endpoint, null); }
      if (!prelude.isEmpty()) { pending = null; } // Even credential retries are unsafe after the first released byte.
      while (!prelude.isEmpty()) {
        Prelude held = prelude.removeFirst();
        // Retain only wire bytes while undecided; never charge a prelude that was discarded on retry.
        track(held.type(), EventEnvelope.read(held.data()), held.data(), held.data());
        if (!relay(new WebSocketResponse(held.data()))) { return false; }
      }
      preludeBytes = 0;
      return true;
    }

    boolean relay(WebSocketResponse frame) {
      // Backpressure only this virtual worker. The close hook can still cancel the socket immediately.
      if (closed) { return false; }
      if (Tio.bSend(channel, frame)) { return true; }
      close(channel);
      Tio.remove(channel, "WebSocket write failed");
      return false;
    }

    boolean observe(String type, Kv event, byte[] original, byte[] payload) throws Exception {
      if ("error".equals(type) || "response.failed".equals(type)) {
        return observeFailure(type, event, original, payload);
      }
      if (record == null) { return true; }
      pending = null; // No replay after any event has been delivered.
      track(type, event, original, payload);
      if ("response.cancelled".equals(type)) {
        finish(499, "Response cancelled");
      } else if ("response.completed".equals(type) || "response.done".equals(type) || "response.incomplete".equals(type)) {
        String id = ProxyJson.object(event.get("response")).getStr("id");
        if (id != null) { responseIds.put(id, record.model); }
        finish(200, null);
      }
      return true;
    }

    boolean observeFailure(String type, Kv event, byte[] original, byte[] payload) throws Exception {
      Kv error = ProxyJson.object(event.get("error"));
      if (error.isEmpty()) {
        error = ProxyJson.object(ProxyJson.object(event.get("response")).get("error"));
        if (error.isEmpty() && "error".equals(type)) {
          error = event;
        }
      }
      boolean expired = "websocket_connection_limit_reached".equals(error.getStr("code"));
      if (expired) { detach(); }
      if (record == null) { return true; }
      int defaultStatus = switch (ProxyJson.text(error, "code", "")) {
        case "invalid_api_key", "authentication_error" -> 401;
        case "permission_denied", "permission_error" -> 403;
        case "rate_limit_exceeded", "insufficient_quota" -> 429;
        case "previous_response_not_found" -> 400;
        default -> ResponsesWebSocketSupport.modelError(error) ? 400 : 502;
      };
      int status = (int) ProxyJson.number(event, "status", ProxyJson.number(event, "status_code",
          ProxyJson.number(error, "status", ProxyJson.number(error, "status_code", defaultStatus))));
      if (!expired) {
        if (status == 401 && !realtime && pending != null && !record.incremental && refresh()) {
          detach();
          attempt();
          return false;
        }
        String after = retryAfter(error);
        if (after == null) { after = retryAfter(event); }
        if (!ResponsesWebSocketSupport.modelError(error) && advance(status, after)) {
          attempt();
          return false;
        }
      }
      pending = null;
      track(type, event, original, payload);
      finish(status, ProxyJson.text(error, "message", "Upstream WebSocket response failed"));
      return true;
    }

    void track(String type, Kv event, byte[] original, byte[] payload) throws Exception {
      if (record.firstByteMs == 0) { record.firstByteMs = Math.max(1, System.currentTimeMillis() - record.timestamp); }
      if (!realtime) Aop.get(ReasoningIssuerService.class).observeEvent(issuerSession, issuer, event);
      Aop.get(ProtocolFormatService.class).usageEvent(record, event);
      if (capture != null) capture.write(original, payload);
      for (NativePlugin plugin : Aop.get(PluginService.class).enabled("websocket_response_observer")) {
        plugin.call("websocket.response_event", Kv.create().set("RequestID", record.id).set("TraceID", record.id).set("SourceFormat", "openai-response")
            .set("Model", record.model).set("RequestedModel", requestedModel).set("Provider", provider.upstreamType).set("AuthID", provider.credentialName)
            .set("EventType", type).set("Payload", PluginHostCallbacks.encode(payload)).set("Metadata", Kv.create()));
      }
    }

    @Override public void lost(WebSocketUpstream source) {
      submit(() -> {
        if (source != upstream) { return; }
        if (!realtime && pending != null) { unsupported("closed_before_event", true); return; }
        detach();
        if (record != null || realtime) { reject(502, "Upstream WebSocket closed"); }
      });
    }

    void detach() {
      stopWatch();
      prelude.clear();
      preludeBytes = 0;
      WebSocketUpstream socket = upstream;
      upstream = null;
      responseIds.clear();
      if (socket != null) { socket.cancel(); }
    }

    void finish(int status, String message) {
      if (record == null) { return; }
      stopWatch();
      RequestRecord done = record;
      record = null;
      pending = null;
      done.error = message;
      done.status = status;
      if (capture != null) {
        try (EventCapture body = capture) {
          capture = null;
          body.finish(done);
        }
      }
      lastActivity = System.nanoTime();
      Aop.get(ProxyService.class).finish(done, provider, settings);
    }

    void stopWatch() {
      if (firstEvent != null) { firstEvent.cancel(false); firstEvent = null; }
    }

    void protocolError() {
      if (!realtime && pending != null) { unsupported("protocol_error", true); }
      else { reject(502, "Invalid upstream WebSocket event"); }
    }

    // Only before any event leaves the session. A declined probe is not a second billable request.
    void unsupported(String reason, boolean remember) {
      if (closed || record == null || pending == null) { return; }
      String id = record.id;
      LOG.info("Request {} client=websocket upstream={} fallback={} code={}", id,
          remember ? "websocket" : "none", reason, ResponsesWebSocketSupport.CODE);
      // A slow full upload is not a capability failure for other sessions on the same endpoint.
      var timeout = "first_event_timeout".equals(reason) ? coldTurn : null;
      if (remember && timeout == null) { SUPPORT.observed(endpoint, reason); }
      SUPPORT.declined(request, requestedModel, issuerSession, id, reason, timeout);
      detach();
      record = null;
      pending = null;
      if (capture != null) capture.close();
      capture = null;
      lastActivity = System.nanoTime();
      Kv detail = Kv.create().set("type", "invalid_request_error").set("code", ResponsesWebSocketSupport.CODE)
          .set("reason", reason).set("fallback_id", id).set("message", "Resend the full turn once over HTTP");
      sendError(Kv.create().set("type", "error").set("status", 400).set("error", detail));
    }

    void reject(int status, String message) {
      reject(status, "websocket_error", message);
    }

    void reject(int status, String code, String message) {
      detach();
      finish(closed ? 499 : status, message);
      error(status, code, message, null);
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
      sendError(event);
    }

    void sendError(Kv event) {
      if (closed) { return; }
      WebSocketResponse frame = WebSocketResponse.fromText(JsonUtils.toJsonWithLongAsNumber(event), "UTF-8");
      if (realtime) { frame.setKeepConnection(false); }
      if (!Tio.send(channel, frame)) { close(channel); }
    }
  }
}
