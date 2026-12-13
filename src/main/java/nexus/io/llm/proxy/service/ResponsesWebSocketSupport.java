package nexus.io.llm.proxy.service;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import com.jfinal.kit.Kv;
import nexus.io.tio.http.common.HttpRequest;

/** Short-lived capability hints only. Never retain inputs, response ids or credentials here. */
final class ResponsesWebSocketSupport {
  static final ResponsesWebSocketSupport INSTANCE = new ResponsesWebSocketSupport(System::nanoTime);
  static final String CODE = "websocket_not_supported";
  static final String FALLBACK_HEADER = "x-llm-proxy-fallback-id";
  record Endpoint(String url, String model) {}
  private record Hint(String reason, long expires) {}
  private record Refusal(String owner, String path, String model, String session, Hint hint) {}
  private final LinkedHashMap<Endpoint, Hint> endpoints = new LinkedHashMap<>();
  private final LinkedHashMap<String, Refusal> refusals = new LinkedHashMap<>();
  private final LongSupplier clock;

  ResponsesWebSocketSupport(LongSupplier clock) { this.clock = clock; }

  synchronized String unsupported(Endpoint endpoint) {
    Hint hint = endpoints.get(endpoint);
    return hint != null && clock.getAsLong() < hint.expires ? hint.reason : null;
  }

  synchronized void observed(Endpoint endpoint, String reason) {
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
  synchronized void declined(HttpRequest request, String model, String session, String id, String reason) {
    if (refusals.size() >= 512) { refusals.pollFirstEntry(); }
    refusals.put(id, new Refusal(String.valueOf(request.getLocalAttribute("proxy.owner")), request.getRequestURI(),
        model, session, new Hint(reason, clock.getAsLong() + TimeUnit.SECONDS.toNanos(60))));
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

  static boolean protocolError(Kv error) {
    String code = ProxyJson.text(error, "code", "");
    return switch (code) {
      case CODE, "unsupported_websocket", "protocol_error", "websocket_protocol_error", "invalid_event",
          "invalid_event_type", "unsupported_event", "unsupported_event_type", "unknown_event_type" -> true;
      default -> "protocol_error".equals(error.get("type"));
    };
  }

  static boolean validEvent(Kv event) {
    String type = ProxyJson.text(event, "type", "");
    return switch (type) {
      case "response.completed", "response.incomplete", "response.done", "response.failed", "response.cancelled" ->
          event.get("response") instanceof java.util.Map<?, ?>;
      case "error" -> !ProxyJson.object(event.get("error")).isEmpty() || event.get("code") != null;
      case "response.created", "response.queued", "response.in_progress" -> true;
      case "response.output_item.added", "response.output_item.done" -> event.get("item") instanceof java.util.Map<?, ?>;
      default -> type.startsWith("response.") && (type.endsWith(".delta") && event.containsKey("delta")
          || type.endsWith(".added") || type.endsWith(".done") || type.endsWith(".in_progress")
          || type.endsWith(".completed") || type.endsWith(".searching") || type.endsWith(".partial_image")
          || type.endsWith(".interpreting") || type.endsWith(".generating") || type.endsWith(".failed"));
    };
  }
}
