package nexus.io.llm.proxy.service;

import java.util.Locale;
import java.util.Map;
import java.util.Set;
import com.jfinal.kit.Kv;

public final class HeaderService {
  private static final Set<String> HOP = Set.of("connection", "keep-alive", "proxy-authenticate",
      "proxy-authorization", "te", "trailer", "transfer-encoding", "upgrade", "host", "content-length", "content-encoding");
  private static final Set<String> EDGE = Set.of("cdn-loop", "forwarded", "via", "x-real-ip", "x-client-ip",
      "true-client-ip");
  private HeaderService() { }

  public static void captureClientContext(nexus.io.llm.proxy.model.RequestRecord record) {
    if (record.requestHeaders == null) return;
    record.originator = contextHeader(record.requestHeaders, "originator");
    String userAgent = contextHeader(record.requestHeaders, "user-agent");
    if (userAgent != null && userAgent.toLowerCase(Locale.ROOT).startsWith("claude-cli/")) {
      record.originator = "claude-code-cli";
    }
    record.session_id = contextHeader(record.requestHeaders, "session-id");
    if (record.session_id == null) {
      record.session_id = contextHeader(record.requestHeaders, "x-claude-code-session-id");
    }
    record.thread_id = contextHeader(record.requestHeaders, "thread-id");
    fillDclSessionIds(record);
  }

  static void fillDclSessionIds(nexus.io.llm.proxy.model.RequestRecord record) {
    if (record.requestHeaders == null) return;
    String session = contextHeader(record.requestHeaders, "x-dcl-session-id");
    if (session == null) return;
    if (record.session_id == null || record.session_id.isBlank()) record.session_id = session;
    if (record.thread_id == null || record.thread_id.isBlank()) record.thread_id = session;
  }

  private static String contextHeader(Map<?, ?> headers, String name) {
    for (String alias : new String[] {name, name.replace('-', '_')}) {
      for (Map.Entry<?, ?> entry : headers.entrySet()) {
        if (alias.equalsIgnoreCase(String.valueOf(entry.getKey())) && entry.getValue() != null) {
          String value = entry.getValue().toString().trim();
          if (!value.isEmpty()) return value;
        }
      }
    }
    return null;
  }

  public static boolean transport(String name) {
    return HOP.contains(name.toLowerCase(Locale.ROOT));
  }

  /**
   * Added by a CDN or reverse proxy in front of this service. They describe the hop to us, not the request,
   * and an upstream behind Cloudflare answers 403 when it receives another zone's copies.
   */
  public static boolean edge(String name) {
    String lower = name.toLowerCase(Locale.ROOT);
    return lower.startsWith("cf-") || lower.startsWith("x-forwarded-") || EDGE.contains(lower);
  }

  public static boolean secret(String name) {
    String lower = name.toLowerCase(Locale.ROOT);
    return lower.contains("authorization") || lower.contains("api-key") || lower.contains("apikey")
        || lower.contains("token") || lower.contains("secret") || lower.equals("cookie") || lower.equals("set-cookie");
  }

  public static Kv redact(Map<?, ?> headers) {
    Kv result = Kv.create();
    if (headers != null) {
      headers.forEach((name, value) -> result.set(name.toString(), secret(name.toString())
          || "x-aliyun-captcha-verify-param".equalsIgnoreCase(name.toString()) ? "[REDACTED]" : value));
    }
    return result;
  }
}
