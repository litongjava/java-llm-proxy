package nexus.io.llm.proxy.service;

import java.io.InputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.Map;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import com.jfinal.kit.Kv;
import nexus.io.chat.UniChatClient;
import nexus.io.jfinal.aop.Aop;
import nexus.io.llm.proxy.model.Provider;
import nexus.io.llm.proxy.model.ProxySettings;
import nexus.io.llm.proxy.model.RequestRecord;
import nexus.io.model.body.RespBodyVo;
import nexus.io.model.exception.BusinessException;
import nexus.io.tio.boot.http.TioRequestContext;
import nexus.io.tio.core.Tio;
import nexus.io.tio.core.ChannelContext;
import nexus.io.tio.http.common.HttpRequest;
import nexus.io.tio.http.common.HttpResponse;
import nexus.io.tio.http.common.sse.SseFrameReader;
import nexus.io.tio.http.server.util.SseEmitter;
import nexus.io.tio.utils.encoder.Utf8Utils;
import nexus.io.tio.utils.environment.EnvUtils;
import nexus.io.tio.utils.json.JsonUtils;
import nexus.io.tio.utils.snowflake.SnowflakeIdUtils;
import nexus.io.tio.utils.validator.ParameterValidator;
import okhttp3.MediaType;
import okhttp3.Headers;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okio.Buffer;
import okio.BufferedSink;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class ProxyService {
  private static final Logger LOG = LoggerFactory.getLogger(ProxyService.class);
  private static final MediaType JSON_UTF8 = MediaType.get("application/json; charset=utf-8");
  private final OkHttpClient client = new OkHttpClient.Builder().connectTimeout(20, TimeUnit.SECONDS)
      .readTimeout(0, TimeUnit.SECONDS).retryOnConnectionFailure(false).followRedirects(false).followSslRedirects(false)
      .build();

  static RequestBody jsonBody(String text) {
    return jsonBody(text, JSON_UTF8);
  }

  private static RequestBody jsonBody(String text, MediaType type) {
    return new RequestBody() {
      private long length = -1;

      @Override public MediaType contentType() { return type; }

      @Override public long contentLength() {
        if (length < 0) length = Utf8Utils.length(text);
        return length;
      }

      @Override public void writeTo(BufferedSink sink) throws IOException {
        // Okio buffers each writeUtf8 argument before emitting complete segments.
        for (int start = 0; start < text.length();) {
          int end = start + Math.min(8192, text.length() - start);
          if (end < text.length() && Character.isHighSurrogate(text.charAt(end - 1))) end--;
          sink.writeUtf8(text, start, end);
          start = end;
        }
      }
    };
  }

  public HttpResponse forward(HttpRequest request, String protocol, String endpoint) throws Exception {
    CredentialRetryState retry = new CredentialRetryState();
    retry.tool = Aop.get(ToolScopeService.class).tool(request);
    while (true) {
      try {
        return forwardAttempt(request, protocol, endpoint, retry);
      } catch (CredentialRetryState.NextCredential next) {
      }
    }
  }

  private HttpResponse forwardAttempt(HttpRequest request, String protocol, String endpoint, CredentialRetryState retry)
      throws Exception {
    HttpResponse response = TioRequestContext.getResponse();
    Kv payload = request.getBodyObject(Kv.class);
    String model = payload.getStr("model");
    if ("gemini".equals(protocol)) {
      String path = request.getRequestURI();
      int colon = path.lastIndexOf(':');
      ParameterValidator.require(colon > path.lastIndexOf('/'), "Gemini model action is required");
      model = path.substring(path.lastIndexOf('/') + 1, colon);
      endpoint = path.substring(colon);
      ParameterValidator.require(endpoint.equals(":generateContent") || endpoint.equals(":streamGenerateContent")
          || endpoint.equals(":countTokens"), "Unknown Gemini action");
    }
    model = ParameterValidator.text(model, "model", 256);
    SettingsService settingsService = Aop.get(SettingsService.class);
    ProxySettings settings = settingsService.snapshot();
    String body = settings.sensitiveWords.isEmpty() ? request.getBodyString()
        : JsonUtils.toJsonWithLongAsNumber(payload);
    checkBody(settings, body);
    String session = session(request, payload);
    String issuerSession = issuerSession(request, session);
    PluginHookService hooks = Aop.get(PluginHookService.class);
    RequestRecord record = new RequestRecord();
    record.id = retry.requestId;
    record.timestamp = retry.startedAt;
    record.method = "POST";
    record.upstreamTransport = "http";
    if ("responses".equals(protocol) && "/responses".equals(endpoint)) {
      if (retry.next == null) {
        retry.fallbackReason = ResponsesWebSocketSupport.INSTANCE.consume(request, model, issuerSession);
      }
      record.fallbackReason = retry.fallbackReason;
    }
    record.path = request.getRequestURI();
    record.protocol = protocol;
    record.model = model;
    record.requestedModel = model;
    record.reasoningEffort = ReasoningEffortService.extract(payload);
    record.apiKeyName = String.valueOf(request.getLocalAttribute("proxy.identity"));
    record.source = request.getHeader("user-agent");
    record.requestHeaders = HeaderService.redact(request.getHeaders());
    record.stream = Boolean.TRUE.equals(payload.getBoolean("stream")) || endpoint.contains("streamGenerateContent");
    Request.Builder ingress = new Request.Builder().url("http://localhost" + request.getRequestURI())
        .post(jsonBody(body));
    request.getHeaders().forEach(ingress::header);
    PluginHookService.Prepared before = hooks.before(ingress.build(), body, record);
    if (before.terminated() != null) {
      try (Response rejected = before.terminated()) {
        record.status = rejected.code();
        record.provider = "plugin";
        response.setStatus(rejected.code());
        rejected.headers().forEach(header -> {
          if (!HeaderService.transport(header.getFirst())) {
            response.addHeader(header.getFirst(), header.getSecond());
          }
        });
        response.setBody(rejected.body() == null ? new byte[0] : rejected.body().bytes());
        if (settings.captureBodies) {
          record.requestBody = request.getBodyString();
          record.responseBody = new String(response.getBody(), StandardCharsets.UTF_8);
        }
        finish(record, new Provider(), settings);
        return response;
      }
    }
    if (before.bodyChanged()) {
      Buffer incomingBody = new Buffer();
      before.request().body().writeTo(incomingBody);
      payload = ProxyJson.parse(incomingBody.readUtf8());
    }
    String routedModel = ProxyJson.text(payload, "model", model);
    record.stream = Boolean.TRUE.equals(payload.getBoolean("stream")) || endpoint.contains("streamGenerateContent");
    PluginHookService.Route route = hooks.route(request, payload, protocol, routedModel, record.stream);
    SettingsService.Selection selection = retry.next != null ? retry.next
        : route.executor() == null
            ? settingsService.select(route.model(), protocol, route.provider(), null, session, Set.of(), retry.tool)
            : new SettingsService.Selection(route.executor(), route.model(), null);
    Provider provider = resolve(selection.provider(), protocol, endpoint);
    record.provider = provider.name;
    record.model = selection.model();
    String upstreamProtocol = provider.protocol;
    String issuerIdentity = Aop.get(ReasoningIssuerService.class).issuer(provider, selection.model());
    Aop.get(ReasoningIssuerService.class).filter(payload, protocol, issuerSession, provider, selection.model());
    ResponsesToolMapping responseTools = "responses".equals(protocol) && !protocol.equals(upstreamProtocol)
        ? new ResponsesToolMapping(payload)
        : null;
    ProtocolConversionService conversion = Aop.get(ProtocolConversionService.class);
    Kv pluginPayload = hooks.transformRequest(payload, protocol, upstreamProtocol, selection.model(), record.stream);
    if (!protocol.equals(upstreamProtocol)) {
      ParameterValidator.require(
          endpoint.equals("/chat/completions") || endpoint.equals("/messages") || endpoint.equals("/responses")
              || endpoint.equals(":generateContent") || endpoint.equals(":streamGenerateContent"),
          "This endpoint requires a provider with the same protocol");
      payload = pluginPayload == null
          ? conversion.request(payload, protocol, upstreamProtocol, selection.model(), record.stream)
          : pluginPayload;
      endpoint = switch (upstreamProtocol) {
      case "anthropic" -> "/messages";
      case "gemini" -> record.stream ? ":streamGenerateContent" : ":generateContent";
      case "responses" -> "/responses";
      default -> "/chat/completions";
      };
    } else if (pluginPayload != null) {
      payload = pluginPayload;
    }
    int captureLimit = EnvUtils.getInt("proxy.capture.max-bytes", BodyCapture.INLINE);
    if (settings.captureBodies) {
      record.requestBody = request.getBodyString();
    }
    OAuthTransportService oauthTransport = Aop.get(OAuthTransportService.class);
    Kv outboundPayload = adapt(request, payload, settings, selection, provider, record, endpoint, retry.tool, session);
    boolean openCodeGo = OpenCodeGoService.supports(provider, endpoint);
    boolean codexCompaction = CodexCompactionService.supports(provider, endpoint);
    Object compactInput = codexCompaction ? outboundPayload.get("input") : null;
    if (codexCompaction) {
      outboundPayload = CodexCompactionService.request(outboundPayload);
    }
    String upstreamBody = JsonUtils.toJsonWithLongAsNumber(outboundPayload);
    record.upstreamRequestBody = settings.captureBodies ? upstreamBody : null;
    String url = UpstreamUrlService.endpoint(provider.baseUrl, upstreamProtocol,
        ("gemini".equals(upstreamProtocol) ? "/" + selection.model() : "")
            + (codexCompaction ? "/responses" : endpoint));
    if (record.stream && "gemini".equals(upstreamProtocol)) {
      url += "?alt=sse";
    }
    url = oauthTransport.url(provider, url, endpoint, record.stream);
    Request.Builder builder = generationRequest(request, before.request().headers(), provider, url, upstreamBody, record.stream);
    oauthTransport.httpHeaders(provider, builder);
    PluginHookService.Prepared prepared = hooks.request(builder.build(), upstreamBody, record, provider);
    String executedPayload;
    if (prepared.bodyChanged()) {
      Buffer executedBody = new Buffer();
      if (prepared.request().body() != null) {
        prepared.request().body().writeTo(executedBody);
      }
      executedPayload = executedBody.readUtf8();
    } else {
      executedPayload = upstreamBody;
    }
    Kv executed = prepared.bodyChanged() ? ProxyJson.parse(executedPayload) : outboundPayload;
    if (!"gemini".equals(upstreamProtocol)) {
      record.model = ProxyJson.text(executedPayload.isBlank() ? outboundPayload : executed, "model", selection.model());
    }
    if (settings.captureBodies) {
      record.upstreamRequestBody = executedPayload;
    }
    record.reasoningEffort = ReasoningEffortService.forRecord(executed, record.reasoningEffort);
    Request upstreamRequest = "devin".equals(provider.upstreamType)
        ? Aop.get(DevinTransportService.class).prepare(prepared.request(), provider, executedPayload)
        : prepared.request();
    if ("codearts".equals(provider.upstreamType)) {
      upstreamRequest = Aop.get(CodeArtsTransportService.class).prepare(upstreamRequest, provider.metadata,
          selection.model());
    }
    if (QoderTransportService.supports(provider.upstreamType)) {
      upstreamRequest = Aop.get(QoderTransportService.class).prepare(upstreamRequest, provider.upstreamType,
          provider.metadata, selection.model());
    }
    Request signedRequest = upstreamRequest;
    record.upstreamRequestHeaders = HeaderService.redact(upstreamRequest.headers().toMultimap());
    response.removeHeaders("x-request-id");
    response.addHeader("x-request-id", record.id);
    Response upstream;
    ResponseStream responseStream;
    byte[] bufferedResponse = null;
    Response owned = null;
    try {
      NativePlugin executor = provider.upstreamType == null ? null
          : Aop.get(PluginService.class).provider(provider.upstreamType, true);
      ManagementHttpService transport = Aop.get(ManagementHttpService.class);
      String proxyUrl = proxyUrl(provider);
      OkHttpClient base = proxyUrl.isBlank() ? client
          : transport.client(proxyUrl, 0).newBuilder().readTimeout(0, TimeUnit.SECONDS).build();
      if (AntigravityTransportService.supports(provider)) {
        // OkHttp adds Connection: Keep-Alive after application interceptors run.
        base = base.newBuilder().addNetworkInterceptor(chain ->
            chain.proceed(chain.request().newBuilder().removeHeader("Connection").build())).build();
      }
      OkHttpClient outbound = UpstreamLifecycle.client(base, request.getChannelContext(), record.id);
      Response rawResponse = prepared.terminated() != null ? prepared.terminated()
          : Aop.get(RequestRetryService.class).execute(provider, () -> "devin".equals(provider.upstreamType)
              ? Aop.get(DevinTransportService.class).execute(outbound, signedRequest, selection.model(), record.stream)
              : executor == null ? UniChatClient.execute(outbound, signedRequest)
                  : executor.execute(signedRequest, provider.metadata, selection.model(), upstreamProtocol,
                      record.stream, executedPayload));
      owned = rawResponse;
      if ("zcode".equals(provider.upstreamType)) {
        Aop.get(ZCodeTransportService.class).rejectAccessChallenge(rawResponse);
      }
      if (rawResponse.code() == 401 && provider.credentialName != null && executor == null
          && prepared.terminated() == null) {
        rawResponse.close();
        CredentialService credentials = Aop.get(CredentialService.class);
        Kv refreshed = credentials.refreshed(provider.credentialName, true);
        provider.apiKey = credentials.accessToken(refreshed);
        if ("devin".equals(provider.upstreamType)) {
          Request retried = Aop.get(DevinTransportService.class).prepare(prepared.request(), provider, executedPayload);
          rawResponse = Aop.get(DevinTransportService.class).execute(outbound, retried, selection.model(),
              record.stream);
        } else if (QoderTransportService.supports(provider.upstreamType)) {
          provider.metadata = refreshed;
          Request retried = Aop.get(QoderTransportService.class).prepare(prepared.request(), provider.upstreamType,
              refreshed, selection.model());
          rawResponse = UniChatClient.execute(outbound, retried);
        } else if ("codearts".equals(provider.upstreamType)) {
          provider.metadata = refreshed;
          Request retried = Aop.get(CodeArtsTransportService.class).prepare(prepared.request(), refreshed,
              selection.model());
          rawResponse = UniChatClient.execute(outbound, retried);
        } else if ("trae".equals(provider.upstreamType) || "loomy".equals(provider.upstreamType)
            || "raccoon".equals(provider.upstreamType) || BuddyService.supports(provider.upstreamType)) {
          provider.metadata = refreshed;
          Request.Builder retried = upstreamRequest.newBuilder().header("Authorization", "Bearer " + provider.apiKey);
          oauthTransport.headers(provider, retried);
          rawResponse = UniChatClient.execute(outbound, retried.build());
        } else {
          rawResponse = UniChatClient.execute(outbound,
              upstreamRequest.newBuilder().header("Authorization", "Bearer " + provider.apiKey).build());
        }
      }
      owned = rawResponse;
      if (prepared.terminated() == null && CredentialRetryState.retryable(rawResponse.code())) {
        if ("zcode".equals(provider.upstreamType)) {
          Aop.get(ZCodeTransportService.class).rejectAccessChallenge(rawResponse);
        }
        Aop.get(RoutingService.class).result(provider, selection.model(), rawResponse.code(),
            rawResponse.header("Retry-After"));
        if (route.executor() == null && retry.advance(provider, route.model(), protocol, route.provider(), session)) {
          rawResponse.close();
          throw new CredentialRetryState.NextCredential();
        }
      }
      record.upstreamResponseHeaders = HeaderService.redact(rawResponse.headers().toMultimap());
      if (settings.captureBodies && rawResponse.body() != null) {
        rawResponse = rawResponse.newBuilder().body(new CapturedResponseBody(rawResponse.body(), record, captureLimit))
            .build();
        owned = rawResponse;
      }
      Response normalized = oauthTransport.response(provider, UpstreamResponseService.normalizeContentType(rawResponse),
          record.stream);
      if (codexCompaction) {
        normalized = CodexCompactionService.response(normalized, compactInput);
      }
      if (normalized.isSuccessful() && normalized.body() != null
          && normalized.header("Content-Type", "").contains("text/event-stream")) {
        int eventLimit = EnvUtils.getInt("proxy.stream.max-event-bytes", 16777216);
        boolean beforeTranslation = hooks.has("response_before_translator");
        boolean nativeRoute = hooks.nativeRoute(upstreamProtocol, protocol);
        boolean translator = !nativeRoute && hooks.has("response_translator");
        boolean afterTranslation = hooks.has("response_after_translator");
        boolean transformed = beforeTranslation || nativeRoute || translator || afterTranslation;
        String originalForResponse = beforeTranslation || translator || afterTranslation ? request.getBodyString() : null;
        String translatedForResponse = originalForResponse == null ? null : executedPayload;
        InputStream events = normalized.body().byteStream();
        // Translators may emit zero or several frames. Meter their input, never the rewritten output.
        if (transformed) {
          ProtocolFormatService format = Aop.get(ProtocolFormatService.class);
          events = new SseFrameInputStream(events, eventLimit, frame -> {
            format.usageFrame(record, frame);
            return beforeTranslation ? hooks.responsePhase(frame, upstreamProtocol, record, originalForResponse,
                translatedForResponse, "response_before_translator", "response.normalize_before") : frame;
          });
        }
        if (nativeRoute) {
          events = new ProtocolEventStream(events, upstreamProtocol, protocol, model, responseTools);
        } else if (translator) {
          events = new SseFrameInputStream(events, eventLimit, frame -> hooks.responsePhase(frame, upstreamProtocol,
              record, originalForResponse, translatedForResponse, "response_translator", "response.translate"));
        }
        if (afterTranslation) {
          events = new SseFrameInputStream(events, eventLimit,
              frame -> hooks.responsePhase(frame, upstreamProtocol, record, originalForResponse, translatedForResponse,
                  "response_after_translator", "response.normalize_after"));
        }
        responseStream = new ResponseStream(events, transformed, issuerSession, issuerIdentity);
        upstream = normalized.newBuilder().removeHeader("Content-Length").build();
      } else {
        responseStream = null;
        upstream = normalized;
        if (normalized.isSuccessful() && "responses".equals(protocol) && normalized.body() != null
            && normalized.header("Content-Type", "").contains("application/json")) {
          // Keep read failures in the credential retry path. Don't rebuild and reread the body.
          bufferedResponse = normalized.body().bytes();
        }
      }
    } catch (CredentialRetryState.NextCredential next) {
      throw next;
    } catch (BusinessException error) {
      if (owned != null) {
        owned.close();
      }
      record.status = error.getStatus();
      record.error = error.getMessage();
      finish(record, provider, settings);
      response.setStatus(error.getStatus());
      return response.respond(RespBodyVo.fail(error.getStatus(), error.getMessage()));
    } catch (Exception error) {
      if (owned != null) {
        owned.close();
      }
      if (error instanceof IOException && !UpstreamLifecycle.disconnected(request.getChannelContext())
          && route.executor() == null) {
        Aop.get(RoutingService.class).result(provider, selection.model(), 502, null);
        if (retry.advance(provider, route.model(), protocol, route.provider(), session)) {
          record.captures().values().forEach(BodyCapture::close);
          throw new CredentialRetryState.NextCredential();
        }
      }
      LOG.warn("Upstream connection failed for request {}", record.id, error);
      record.status = UpstreamLifecycle.disconnected(request.getChannelContext()) ? 499 : 502;
      record.error = record.status == 499 ? "Client disconnected" : "Upstream connection failed";
      finish(record, provider, settings);
      response.setStatus(record.status);
      return response.respond(RespBodyVo.fail(record.status, record.error));
    }
    record.firstByteMs = System.currentTimeMillis() - record.timestamp;
    record.status = upstream.code();
    Aop.get(RoutingService.class).result(provider, selection.model(), upstream.code(), upstream.header("Retry-After"));
    record.responseHeaders = HeaderService.redact(upstream.headers().toMultimap());
    response.setStatus(upstream.code());
    upstream.headers().forEach(pair -> {
      if (!HeaderService.transport(pair.getFirst()) && !HeaderService.secret(pair.getFirst())) {
        response.addHeader(pair.getFirst(), pair.getSecond());
      }
    });
    String contentType = upstream.header("Content-Type", "application/json");
    if (contentType.contains("text/event-stream") && upstream.isSuccessful()) {
      // Response headers and SSE keepalives are not generated model output.
      record.firstByteMs = 0;
      record.stream = true;
      response.addServerSentEventsHeader();
      response.setSend(false);
      response.setSkipGzipped(true);
      response.addHeader("Transfer-Encoding", "chunked");
      ChannelContext downstream = request.getChannelContext();
      PluginHookService.StreamHooks streamHooks = hooks.streamHooks();
      boolean streamPlugins = streamHooks.active();
      String originalForStream = streamPlugins ? request.getBodyString() : null;
      String translatedForStream = streamPlugins ? executedPayload : null;
      Thread.startVirtualThread(() -> stream(downstream, originalForStream, response, upstream, record, provider,
          settings, captureLimit, translatedForStream, streamHooks, responseStream));
      return response;
    }
    try (upstream) {
      byte[] original = bufferedResponse != null ? bufferedResponse
          : upstream.body() == null ? new byte[0] : upstream.body().bytes();
      CapturedResponseBody captured = upstream.body() instanceof CapturedResponseBody source ? source : null;
      byte[] bytes = original;
      if (openCodeGo && upstream.code() == 400 && contentType.contains("json")) {
        bytes = OpenCodeGoService.modelError(bytes, record.model);
      }
      if (contentType.contains("json")) {
        ReasoningIssuerService issuers = bufferedResponse == null ? null : Aop.get(ReasoningIssuerService.class);
        Kv event = issuers == null ? null : issuers.observeBuffered(issuerSession, issuerIdentity, bytes);
        ProtocolFormatService format = Aop.get(ProtocolFormatService.class);
        if (event != null) {
          format.usageEvent(record, event);
        } else {
          String json = bytes == original && captured != null && captured.capturedAll(record, bytes.length)
              && record.upstreamResponseBody != null ? record.upstreamResponseBody : new String(bytes, StandardCharsets.UTF_8);
          if (issuers != null) issuers.observeBody(issuerSession, issuerIdentity, bytes.length, json);
          format.usage(record, json);
        }
      }
      byte[] pluginResponse = upstream.isSuccessful() && contentType.contains("json")
          ? hooks.transformResponse(bytes, upstreamProtocol, record, request.getBodyString(), executedPayload)
          : null;
      if (pluginResponse != null) {
        bytes = pluginResponse;
      } else if (!protocol.equals(upstreamProtocol) && upstream.isSuccessful() && contentType.contains("json")) {
        Kv convertedResponse = conversion.response(ProxyJson.parse(new String(bytes, StandardCharsets.UTF_8)),
            upstreamProtocol, protocol, model);
        if (responseTools != null) {
          responseTools.restore(convertedResponse);
        }
        bytes = JsonUtils.toJsonWithLongAsNumber(convertedResponse).getBytes(StandardCharsets.UTF_8);
      }
      Kv modifiedHeaders = Kv.create().set(upstream.headers().toMultimap());
      if (upstream.isSuccessful()) {
        bytes = hooks.response(bytes, record, modifiedHeaders);
      }
      for (String name : upstream.headers().names()) {
        if (!HeaderService.transport(name)) {
          response.removeHeaders(name);
        }
      }
      modifiedHeaders.forEach((key, value) -> {
        if (!HeaderService.transport(key.toString()) && !HeaderService.secret(key.toString())) {
          for (Object header : ProxyJson.list(value)) {
            response.addHeader(key.toString(), header.toString());
          }
        }
      });
      record.responseHeaders = HeaderService.redact(modifiedHeaders);
      response.setBody(bytes);
      if (settings.captureBodies && (captured == null || !captured.shareBuffered(record, original, bytes))) {
        BodyCapture capture = new BodyCapture(captureLimit);
        capture.write(bytes);
        capture.finish(record, "responseBody");
      }
    } catch (Exception error) {
      LOG.warn("Upstream response processing failed for request {}", record.id, error);
      record.error = "Upstream response read failed";
      record.status = 502;
      response.setStatus(502);
      response.respond(RespBodyVo.fail(502, record.error));
    } finally {
      finish(record, provider, settings);
    }
    return response;
  }

  static void checkBody(ProxySettings settings, String body) {
    for (String word : settings.sensitiveWords) {
      ParameterValidator.require(word.isBlank() || !body.contains(word), "Request contains a blocked phrase");
    }
  }

  static String session(HttpRequest request, Kv payload) {
    String kind = request.getHeader("x-dcl-request-kind");
    // Auxiliary calls and operators can report the parent session for observability.
    boolean mainTurn = (kind == null || kind.isBlank() || "turn".equalsIgnoreCase(kind))
        && !"operator".equalsIgnoreCase(request.getHeader("x-dcl-role"));
    return firstNonBlank(request.getHeader("x-session-id"), request.getHeader("session_id"),
        ProxyJson.object(payload.get("metadata")).getStr("session_id"), mainTurn ? request.getHeader("x-dcl-session-id") : null);
  }

  static String issuerSession(HttpRequest request, String session) {
    return firstNonBlank(request.getHeader("x-session-id"), request.getHeader("session-id"),
        request.getHeader("session_id"), request.getHeader("x-dcl-session-id"), request.getHeader("x-opencode-session"), session);
  }

  static Provider resolve(Provider selected, String protocol, String endpoint) {
    return selected.protocolEndpoints != null && !selected.protocolEndpoints.isEmpty()
        ? Aop.get(MultiProtocolService.class).resolve(selected, protocol)
        : Aop.get(DeepSeekTransportService.class).nativeProvider(selected, protocol, endpoint);
  }

  static String proxyUrl(Provider provider) {
    return ProxyJson.text(provider.metadata, "proxy_url", ProxyJson.text(provider.metadata, "proxy-url",
        Aop.get(ManagementHttpService.class).configuredProxy()));
  }

  static Kv adapt(HttpRequest request, Kv payload, ProxySettings settings, SettingsService.Selection selection,
      Provider provider, RequestRecord record, String endpoint, String tool, String session) throws Exception {
    String target = provider.upstreamType == null ? provider.protocol : provider.upstreamType;
    if (!"gemini".equals(provider.protocol)) { payload.set("model", selection.model()); }
    if (selection.reasoningEffort() != null && !selection.reasoningEffort().isBlank()) {
      payload.set("reasoning_effort", selection.reasoningEffort());
    }
    settings.payloadDefaults.forEach(payload::putIfAbsent);
    payload.putAll(settings.payloadOverrides);
    settings.payloadRemove.forEach(payload::remove);
    PayloadRuleService rules = Aop.get(PayloadRuleService.class);
    payload = rules.apply(payload, selection.model(), target, record.protocol, Kv.create().set(request.getHeaders()));
    payload = rules.applyRules(payload, ProxyJson.object(Aop.get(ToolScopeService.class).config(tool).get("payload")),
        record.requestedModel, target, record.protocol, record.requestHeaders);
    if (record.stream && "openai".equals(provider.protocol) && "/chat/completions".equals(endpoint)) {
      payload.set("stream_options", ProxyJson.object(payload.get("stream_options")).set("include_usage", true));
    }
    payload = Aop.get(PluginHookService.class).thinking(payload, provider, selection.model());
    if (!"websocket".equals(record.transport) || !ResponsesWebSocketSupport.codexAccount(provider)) {
      payload = Aop.get(OAuthTransportService.class).payload(provider, payload, selection.model(), endpoint, session);
    }
    if (OpenCodeGoService.supports(provider, endpoint)) { OpenCodeGoService.prepareTools(payload); }
    return payload;
  }

  static Request.Builder generationRequest(HttpRequest request, Headers client, Provider provider, String url,
      String body, boolean stream) {
    Request.Builder builder = new Request.Builder().url(url);
    if (KimiTransportService.supports(provider)) {
      builder.header("Accept", stream ? "text/event-stream" : "application/json");
    }
    headers(request, client, builder, provider);
    // OkHttp replaces Content-Type with the body's type, even if a header is already set.
    MediaType type = AntigravityTransportService.supports(provider)
        ? MediaType.get(builder.build().header("Content-Type")) : JSON_UTF8;
    return builder.post(jsonBody(body, type));
  }

  static void headers(HttpRequest request, Headers headers, Request.Builder builder, Provider provider) {
    boolean kimi = KimiTransportService.supports(provider);
    if (AntigravityTransportService.supports(provider)) {
      AntigravityTransportService.headers(provider, headers, builder);
    } else headers.forEach(header -> {
      String name = header.getFirst();
      if (kimi && KimiTransportService.skipClientHeader(name, provider.protocol)) { return; }
      if (!HeaderService.transport(name) && !HeaderService.edge(name) && !HeaderService.secret(name) && !name.equalsIgnoreCase(ResponsesWebSocketSupport.FALLBACK_HEADER)
          && !name.equalsIgnoreCase("accept-encoding")
          && !name.equalsIgnoreCase("origin") && !name.equalsIgnoreCase("referer")) {
        builder.header(name, header.getSecond());
      }
    });
    if (provider.apiKey != null && !provider.apiKey.isBlank()) {
      if ("oauth".equals(provider.authType)) {
        builder.header("Authorization", "Bearer " + provider.apiKey);
        if ("claude".equals(provider.upstreamType)) { builder.header("anthropic-beta", "oauth-2025-04-20"); }
      } else if ("anthropic".equals(provider.protocol)) {
        builder.header("x-api-key", provider.apiKey);
      } else if ("gemini".equals(provider.protocol)) {
        builder.header("x-goog-api-key", provider.apiKey);
      } else { builder.header("Authorization", "Bearer " + provider.apiKey); }
    }
    if ("anthropic".equals(provider.protocol) && request.getHeader("anthropic-version") == null) {
      builder.header("anthropic-version", "2023-06-01");
    }
    if (provider.headers != null) {
      provider.headers.forEach((name, value) -> {
        if (!HeaderService.transport(name.toString())) {
          String configured = String.valueOf(value);
          String actual = configured.startsWith("$") ? request.getHeader(configured.substring(1).toLowerCase(java.util.Locale.ROOT)) : configured;
          if (actual != null) { builder.header(name.toString(), actual); }
        }
      });
    }
  }

  record ResponseStream(InputStream input, boolean transformed, String session, String issuer) {}

  void stream(ChannelContext downstream, String originalBody, HttpResponse response, Response upstream,
      RequestRecord record, Provider provider, ProxySettings settings, int limit, String upstreamBody,
      PluginHookService.StreamHooks streamHooks) {
    stream(downstream, originalBody, response, upstream, record, provider, settings, limit, upstreamBody, streamHooks, null);
  }

  void stream(ChannelContext downstream, String originalBody, HttpResponse response, Response upstream,
      RequestRecord record, Provider provider, ProxySettings settings, int limit, String upstreamBody,
      PluginHookService.StreamHooks streamHooks, ResponseStream events) {
    PluginHookService hooks = Aop.get(PluginHookService.class);
    Kv headers = Kv.create().set(upstream.headers().toMultimap());
    List<byte[]> history = new ArrayList<>();
    CapturedResponseBody shared = settings.captureBodies && !streamHooks.active() && (events == null || !events.transformed())
        && upstream.body() instanceof CapturedResponseBody body && body.claimStream() ? body : null;
    BodyCapture capture = settings.captureBodies && shared == null ? new BodyCapture(limit) : null;
    long forwarded = 0;
    long index = 0;
    int historyBytes = 0;
    boolean completed = false;
    try (upstream; InputStream input = events == null ? upstream.body().byteStream() : events.input()) {
      hooks.streamChunk(streamHooks, new byte[0], -1, record, headers, originalBody, upstreamBody, history);
      for (String name : upstream.headers().names()) {
        if (!HeaderService.transport(name)) {
          response.removeHeaders(name);
        }
      }
      headers.forEach((key, values) -> {
        if (!HeaderService.transport(key.toString()) && !HeaderService.secret(key.toString())) {
          for (Object value : ProxyJson.list(values)) {
            response.addHeader(key.toString(), value.toString());
          }
        }
      });
      record.responseHeaders = HeaderService.redact(headers);
      if (!sendStreamHeaders(downstream, response)) {
        throw new DownstreamDisconnectedException();
      }
      var frames = new SseFrameReader(input, EnvUtils.getInt("proxy.stream.max-event-bytes", 16777216));
      ProtocolFormatService format = Aop.get(ProtocolFormatService.class);
      ReasoningIssuerService issuers = Aop.get(ReasoningIssuerService.class);
      // Only direct streams without a separate capture or plugin can send the reader's HTTP chunk as-is.
      boolean direct = events != null && !events.transformed() && !streamHooks.active() && capture == null;
      while (true) {
        if (direct) {
          // Flush the first output on its own. Never wait for another read to fill a chunk.
          SseFrameReader.Chunk chunk = record.firstByteMs == 0 ? frames.nextChunk() : frames.nextBatch();
          if (chunk == null) break;
          int offset = chunk.offset();
          for (int i = 0; i < chunk.frameCount(); i++) {
            int length = chunk.frameLength(i);
            Kv event = format.usageFrame(record, chunk.wire(), offset, length);
            if (event != null) {
              issuers.observeFrame(events.session(), events.issuer(), length, event);
              if (record.firstByteMs == 0 && StreamOutputService.hasOutput(event)) {
                record.firstByteMs = Math.max(1, System.currentTimeMillis() - record.timestamp);
              }
            }
            offset += length;
          }
          index += chunk.frameCount();
          forwarded += chunk.length();
          if (!sendStreamFrame(downstream, chunk)) throw new DownstreamDisconnectedException();
          continue;
        }
        byte[] frame = frames.nextFrame();
        if (frame == null) break;
        Kv event = null;
        if (events != null) {
          if (events.transformed()) {
            issuers.observe(events.session(), events.issuer(), frame);
          } else {
            event = format.usageFrame(record, frame);
            if (event != null) issuers.observeFrame(events.session(), events.issuer(), frame.length, event);
          }
        }
        byte[] chunk = hooks.streamChunk(streamHooks, frame, index++, record, headers, originalBody, upstreamBody,
            history);
        if (chunk.length == 0) {
          continue;
        }
        if (record.firstByteMs == 0 && (event != null && chunk == frame
            ? StreamOutputService.hasOutput(event) : StreamOutputService.hasOutput(chunk))) {
          record.firstByteMs = Math.max(1, System.currentTimeMillis() - record.timestamp);
        }
        if (streamHooks.history()) {
          history.add(chunk);
          historyBytes += chunk.length;
          while (history.size() > 64 || historyBytes > 1048576) {
            historyBytes -= history.removeFirst().length;
          }
        } else if (!history.isEmpty()) {
          history.clear();
          historyBytes = 0;
        }
        if (shared != null) {
          forwarded += chunk.length;
        } else if (capture != null) {
          if (chunk == frame) capture.writeFrame(frame);
          else capture.write(chunk);
        }
        if (!sendStreamChunk(downstream, chunk)) {
          throw new DownstreamDisconnectedException();
        }
      }
      completed = true;
    } catch (DownstreamDisconnectedException cancelled) {
      record.error = "Client disconnected";
      record.status = 499;
      LOG.info("Client disconnected from stream for request {}", record.id);
    } catch (Exception error) {
      LOG.warn("Stream interrupted for request {} (upstreamStatus={}, processedFrames={}, elapsedMs={})", record.id,
          upstream.code(), index, System.currentTimeMillis() - record.timestamp, error);
      record.error = UpstreamLifecycle.disconnected(downstream) ? "Client disconnected" : "Stream interrupted";
      record.status = UpstreamLifecycle.disconnected(downstream) ? 499 : 502;
    } finally {
      if (shared != null) shared.finishStream(record, forwarded);
      else if (capture != null) capture.finish(record, "responseBody");
      finish(record, provider, settings);
      // A complete response ends its chunked body and leaves the connection
      // open for the client's next request. Closing it without a
      // "Connection: close" header made the client reuse a dead connection
      // and fail that request. An interrupted stream still closes, so the
      // client sees it as incomplete.
      if (completed && keepAlive(response)) {
        endStream(downstream);
      } else {
        closeStream(downstream);
      }
    }
  }

  static boolean keepAlive(HttpResponse response) {
    HttpRequest request = response.getHttpRequest();
    return request == null || request.isKeepConnection();
  }

  void endStream(ChannelContext downstream) {
    SseEmitter.pushChunk(downstream, new byte[0]);
  }

  private static class DownstreamDisconnectedException extends IOException {
  }

  boolean sendStreamHeaders(ChannelContext downstream, HttpResponse response) {
    return Tio.bSend(downstream, response);
  }

  boolean sendStreamChunk(ChannelContext downstream, byte[] chunk) {
    return SseEmitter.pushChunk(downstream, chunk);
  }

  boolean sendStreamFrame(ChannelContext downstream, SseFrameReader.Chunk chunk) {
    return SseEmitter.pushFrame(downstream, chunk);
  }

  void closeStream(ChannelContext downstream) {
    SseEmitter.closeChunkConnection(downstream);
  }

  void finish(RequestRecord record, Provider provider, ProxySettings settings) {
    record.durationMs = System.currentTimeMillis() - record.timestamp;
    LOG.info("Request {} status={} client={} upstream={} fallback={}", record.id, record.status,
        record.transport, record.upstreamTransport, record.fallbackReason);
    record.cost = (record.inputTokens * provider.inputPrice + record.outputTokens * provider.outputPrice) / 1000000;
    try {
      LogService errors = record.status >= 400 ? Aop.get(LogService.class) : null;
      Aop.get(StorageService.class).record(record, settings.retentionDays, errors);
      Aop.get(PluginHookService.class).completed(record);
    } catch (RuntimeException error) {
      LOG.error("Could not persist request {}", record.id, error);
    } finally {
      // Storage, error logging and completion hooks have finished with both captures.
      BodyCapture.release(record);
    }
  }

  private static String firstNonBlank(String... values) {
    for (String value : values) {
      if (value != null && !value.isBlank()) { return value; }
    }
    return null;
  }
}
