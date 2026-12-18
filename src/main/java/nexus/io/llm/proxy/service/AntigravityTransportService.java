package nexus.io.llm.proxy.service;

import java.util.List;
import java.util.Locale;
import nexus.io.llm.proxy.model.Provider;
import nexus.io.tio.utils.environment.EnvUtils;
import okhttp3.Headers;
import okhttp3.Request;

final class AntigravityTransportService {
  private static final List<String> NATIVE_HEADERS = List.of("X-Goog-Request-Reason", "X-Vertex-AI-LLM-Shared-Request-Type");

  static boolean supports(Provider provider) {
    return "antigravity".equals(provider.upstreamType) && "oauth".equals(provider.authType);
  }

  static void headers(Provider provider, Headers client, Request.Builder upstream) {
    upstream.header("Content-Type", "application/json").header("User-Agent", userAgent(provider));
    for (String name : NATIVE_HEADERS) {
      for (String value : client.values(name)) {
        if (value.isBlank()) { continue; }
        if (!value.contains("\r") && !value.contains("\n")) { upstream.header(name, value.trim()); }
        break;
      }
    }
  }

  private static String userAgent(Provider provider) {
    String agent = ProxyJson.text(provider.metadata, "user_agent", EnvUtils.get("proxy.oauth.antigravity.user-agent", "")).trim();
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
