package nexus.io.llm.proxy.service;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import com.jfinal.kit.Kv;
import nexus.io.llm.proxy.model.Provider;
import nexus.io.tio.utils.environment.EnvUtils;
import okhttp3.Headers;
import okhttp3.Request;

final class AntigravityTransportService {
  static final String BASE_URL = "https://daily-cloudcode-pa.googleapis.com/v1internal";
  private static final List<String> NATIVE_HEADERS = List.of("X-Goog-Request-Reason", "X-Vertex-AI-LLM-Shared-Request-Type");

  static boolean supports(Provider provider) {
    return "antigravity".equals(provider.upstreamType) && "oauth".equals(provider.authType);
  }

  static void applySession(Provider provider, Kv body, String session) {
    Kv labels = ProxyJson.object(body.get("labels"));
    if (session == null || session.isBlank()) {
      session = ProxyJson.text(body, "sessionId", ProxyJson.text(labels, "cascade_id", null));
    }
    String account = provider.id == null || provider.id.isBlank() ? provider.credentialName : provider.id;
    if (session == null || account == null || account.isBlank()) { return; }
    String identity = "antigravity\0" + account + "\0" + session;
    String cascade = UUID.nameUUIDFromBytes(identity.getBytes(StandardCharsets.UTF_8)).toString();
    // Antigravity uses the signed decimal FNV-1a 64 hash of the cascade UUID.
    long hash = 0xcbf29ce484222325L;
    for (byte b : cascade.getBytes(StandardCharsets.US_ASCII)) {
      hash = (hash ^ (b & 0xffL)) * 0x100000001b3L;
    }
    body.set("sessionId", Long.toString(hash)).set("labels", labels.set("cascade_id", cascade));
  }

  static void headers(Provider provider, Headers client, Request.Builder upstream) {
    upstream.header("Content-Type", "application/json").header("User-Agent", userAgent(provider.metadata));
    for (String name : NATIVE_HEADERS) {
      for (String value : client.values(name)) {
        if (value.isBlank()) { continue; }
        if (!value.contains("\r") && !value.contains("\n")) { upstream.header(name, value.trim()); }
        break;
      }
    }
  }

  static String userAgent(Kv credential) {
    String agent = ProxyJson.text(credential, "user_agent", EnvUtils.get("proxy.oauth.antigravity.user-agent", "")).trim();
    if (!agent.isEmpty()) {
      String lower = agent.toLowerCase(Locale.ROOT);
      int suffix = lower.indexOf(" google-api-nodejs-client/");
      return lower.startsWith("antigravity/") && suffix > 0 ? agent.substring(0, suffix).trim() : agent;
    }
    String platform = EnvUtils.get("proxy.oauth.antigravity.user-agent-platform", "darwin/arm64").trim();
    if ("host".equals(platform)) { platform = PluginService.os() + "/" + PluginService.arch(); }
    String[] parts = platform.split("/");
    if (parts.length != 2 || parts[0].isBlank() || parts[1].isBlank()) { parts = new String[] {"darwin", "arm64"}; }
    // CLIProxyAPI v8.1.29 pairs the Hub version with its Google changelist.
    return "antigravity/hub/2.40.0 (aidev_client; os_type=" + parts[0] + "; arch=" + parts[1] + "; cl=1042482837)";
  }
}
