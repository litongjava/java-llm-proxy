package nexus.io.llm.proxy.service;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import com.jfinal.kit.Kv;
import nexus.io.llm.proxy.model.Provider;
import nexus.io.tio.http.common.HttpRequest;

/** Short-lived capability hints only. Never retain inputs, response ids or credentials here. */
final class ResponsesWebSocketSupport {
  static final ResponsesWebSocketSupport INSTANCE = new ResponsesWebSocketSupport(System::nanoTime);
  static final String CODE = "websocket_not_supported";
  static final String FALLBACK_HEADER = "x-llm-proxy-fallback-id";
  record Endpoint(String url, String model) {}
  record ColdTurn(String owner, String path, String session, String requestedModel, String provider, String model) {}
  private record Hint(String reason, long expires) {}
  private record Refusal(String owner, String path, String model, String session, Hint hint, ColdTurn timeout) {}
  private final LinkedHashMap<Endpoint, Hint> endpoints = new LinkedHashMap<>();
  private final LinkedHashMap<String, Refusal> refusals = new LinkedHashMap<>();
  private final LinkedHashMap<ColdTurn, Long> backoffs = new LinkedHashMap<>();
  private final LongSupplier clock;

  ResponsesWebSocketSupport(LongSupplier clock) { this.clock = clock; }

  static ColdTurn coldTurn(HttpRequest request, String session, String requestedModel, String provider, String model, int bytes) {
    if (bytes < 2 * 1024 * 1024 || session == null || session.isBlank() || session.length() > 256
        || !session.equals(request.getHeader("x-dcl-session-id")) || provider == null || provider.isBlank()) { return null; }
    return new ColdTurn(String.valueOf(request.getLocalAttribute("proxy.owner")), request.getRequestURI(), session,
        requestedModel, provider, model);
  }

  synchronized String unsupported(Endpoint endpoint) {
    if (endpoint == null) { return null; }
    Hint hint = endpoints.get(endpoint);
    return hint != null && clock.getAsLong() < hint.expires ? hint.reason : null;
  }

  synchronized void observed(Endpoint endpoint, String reason) {
    if (endpoint == null) { return; }
    Hint old = endpoints.remove(endpoint);
    // A valid first event is evidence of support, a 101 is not. Briefly back off after a transient loss.
    long now = clock.getAsLong();
    if (reason != null && old != null && old.reason != null && now < old.expires) {
      endpoints.put(endpoint, old); // Concurrent probes must not extend a short backoff.
      return;
    }
    int seconds = reason == null ? 600 : old != null && old.reason == null && now < old.expires ? 3 : 30;
    if (endpoints.size() >= 256) { endpoints.pollFirstEntry(); }
    endpoints.put(endpoint, new Hint(reason, now + TimeUnit.SECONDS.toNanos(seconds)));
  }

  // The client owns the resend. Attach the diagnostic to that one HTTP record, not a second usage row.
  synchronized void declined(HttpRequest request, String model, String session, String id, String reason, ColdTurn timeout) {
    if (refusals.size() >= 512) { refusals.pollFirstEntry(); }
    refusals.put(id, new Refusal(String.valueOf(request.getLocalAttribute("proxy.owner")), request.getRequestURI(),
        model, session, new Hint(reason, clock.getAsLong() + TimeUnit.SECONDS.toNanos(60)), timeout));
  }

  synchronized boolean skipProbe(ColdTurn turn) {
    Long until = backoffs.remove(turn);
    return until != null && clock.getAsLong() < until;
  }

  synchronized String consume(HttpRequest request, String model, String session) {
    String id = request.getHeader(FALLBACK_HEADER);
    if (id == null && session == null) { return null; }
    String owner = String.valueOf(request.getLocalAttribute("proxy.owner"));
    long now = clock.getAsLong();
    var entries = refusals.entrySet().iterator();
    while (entries.hasNext()) {
      var entry = entries.next();
      Refusal refusal = entry.getValue();
      if (now >= refusal.hint.expires) { entries.remove(); continue; }
      if (refusal.owner.equals(owner) && refusal.path.equals(request.getRequestURI()) && refusal.model.equals(model)
          && (id != null ? id.equals(entry.getKey()) : session.equals(refusal.session))) {
        entries.remove();
        // Only an explicit, matching HTTP resend proves this client can handle a fast decline.
        ColdTurn timeout = refusal.timeout;
        if (timeout != null && id != null && timeout.session.equals(session)
            && timeout.session.equals(request.getHeader("x-dcl-session-id"))) {
          if (backoffs.size() >= 256) { backoffs.pollFirstEntry(); }
          backoffs.put(timeout, now + TimeUnit.SECONDS.toNanos(90));
        }
        return refusal.hint.reason;
      }
    }
    return null;
  }

  static boolean accountError(int status) { return status == 401 || status == 402 || status == 403 || status == 429; }

  static Kv handshakeError(String body) {
    try {
      Kv parsed = ProxyJson.parse(body);
      if (parsed.get("error") instanceof String text) { return Kv.create().set("message", text); }
      return parsed.containsKey("error") ? ProxyJson.object(parsed.get("error")) : parsed;
    } catch (RuntimeException invalid) {
      // Recognize plain-text model rejections without echoing an arbitrary HTML response to the client.
      return modelError(Kv.create().set("message", body.strip())) ? Kv.create().set("code", "model_not_found") : Kv.create();
    }
  }

  static boolean modelError(Kv error) {
    String code = ProxyJson.text(error, "code", "").toLowerCase(Locale.ROOT);
    String message = ProxyJson.text(error, "message", "").toLowerCase(Locale.ROOT);
    return code.contains("model") || ProxyJson.text(error, "type", "").startsWith("model_") || "model".equals(error.get("param"))
        || message.startsWith("model ") || message.contains("model not found") || message.contains("unknown model")
        || message.contains("invalid model") || message.contains("unsupported model")
        || message.contains("model ") && (message.contains("does not exist") || message.contains("not supported"));
  }

  static boolean codexAccount(Provider provider) {
    // The API Access section is also named "codex", but may point at an unrelated Responses service.
    return "oauth".equals(provider.authType) && "codex".equals(provider.upstreamType)
        || "https://chatgpt.com/backend-api/codex".equals(provider.baseUrl);
  }

  static Endpoint cacheKey(Provider provider, String model) {
    // A single bad frame on the shared Codex endpoint must not suppress another account's socket.
    return codexAccount(provider) ? null : new Endpoint(provider.baseUrl, model);
  }

  // Evidence of a turn, NOT an allowlist for forwarding. Unknown events and telemetry may occur
  // anywhere, including before response.created and between the last delta and response.completed.
  static boolean startsTurn(String type) {
    return switch (type) {
      case "error", "response.created", "response.queued", "response.in_progress", "response.completed",
          "response.incomplete", "response.done", "response.failed", "response.cancelled",
          "response.output_item.added", "response.output_item.done", "response.content_part.added",
          "response.content_part.done", "response.output_text.delta", "response.output_text.done",
          "response.output_text.annotation.added", "response.refusal.delta", "response.refusal.done",
          "response.reasoning_summary_part.added", "response.reasoning_summary_part.done",
          "response.reasoning_summary_text.delta", "response.reasoning_summary_text.done",
          "response.reasoning_text.delta", "response.reasoning_text.done", "response.reasoning.delta",
          "response.function_call_arguments.delta", "response.function_call_arguments.done",
          "response.custom_tool_call_input.delta", "response.custom_tool_call_input.done",
          "response.audio.delta", "response.audio.done", "response.audio_transcript.delta", "response.audio_transcript.done",
          "response.web_search_call.in_progress", "response.web_search_call.searching", "response.web_search_call.completed",
          "response.file_search_call.in_progress", "response.file_search_call.searching", "response.file_search_call.completed",
          "response.code_interpreter_call.in_progress", "response.code_interpreter_call.interpreting",
          "response.code_interpreter_call.completed", "response.code_interpreter_call_code.delta", "response.code_interpreter_call_code.done",
          "response.image_generation_call.in_progress", "response.image_generation_call.generating",
          "response.image_generation_call.partial_image", "response.image_generation_call.completed",
          "response.mcp_call.in_progress", "response.mcp_call.completed", "response.mcp_call.failed",
          "response.mcp_call_arguments.delta", "response.mcp_call_arguments.done",
          "response.mcp_list_tools.in_progress", "response.mcp_list_tools.completed", "response.mcp_list_tools.failed" -> true;
      default -> false;
    };
  }
}
