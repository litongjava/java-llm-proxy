package nexus.io.llm.proxy.handler;

import com.jfinal.kit.Kv;
import java.util.ArrayList;
import java.util.List;
import nexus.io.jfinal.aop.Aop;
import nexus.io.llm.proxy.model.ApiKey;
import nexus.io.llm.proxy.model.ProxySettings;
import nexus.io.llm.proxy.service.DesktopConfigService;
import nexus.io.llm.proxy.service.ManagementHttpService;
import nexus.io.llm.proxy.service.ProxyJson;
import nexus.io.llm.proxy.service.SettingsService;
import nexus.io.model.body.RespBodyVo;
import nexus.io.tio.boot.http.TioRequestContext;
import nexus.io.tio.http.common.HttpRequest;
import nexus.io.tio.http.common.HttpResponse;
import nexus.io.tio.utils.environment.EnvUtils;

public class WebSettingsHandler {
  public HttpResponse handle(HttpRequest request) {
    int port = EnvUtils.getInt("server.port", 8318);
    String boundHost = EnvUtils.get("server.address", "127.0.0.1");
    boolean wildcard = boundHost.isBlank() || "0.0.0.0".equals(boundHost) || "::".equals(boundHost)
        || "[::]".equals(boundHost);
    // A wildcard bind has no client-facing host; mirror the address the browser used.
    String host = wildcard ? requestedHost(request) : boundHost;
    boolean allowLan = wildcard || !("127.0.0.1".equals(host) || "localhost".equalsIgnoreCase(host) || "::1".equals(host));
    ProxySettings settings = Aop.get(SettingsService.class).snapshot();
    DesktopConfigService config = Aop.get(DesktopConfigService.class);
    Kv routing = ProxyJson.object(config.section("routing"));
    Kv cooldown = ProxyJson.object(config.section("routing", "cooldown"));
    Kv retry = ProxyJson.object(config.section("routing", "retry"));
    Kv streaming = ProxyJson.object(config.section("requests", "streaming"));
    Kv legacyStreaming = ProxyJson.object(config.section("streaming"));
    Kv logs = ProxyJson.object(config.section("observability", "logs"));
    Kv usage = ProxyJson.object(config.section("observability", "usage"));
    Kv server = ProxyJson.object(config.section("server"));
    Kv tlsConfig = ProxyJson.object(config.section("server", "tls"));
    if (tlsConfig.isEmpty()) {
      tlsConfig = ProxyJson.object(config.section("tls"));
    }

    List<Kv> apiKeys = new ArrayList<>();
    if (settings.apiKeys != null) {
      for (ApiKey key : settings.apiKeys) {
        apiKeys.add(Kv.create().set("apiKey", key.key).set("remark", key.name == null ? "" : key.name));
      }
    }
    String managementToken = EnvUtils.get("proxy.management-token");
    String proxyUrl = Aop.get(ManagementHttpService.class).configuredProxy();
    Kv gui = Kv.create().set("host", host).set("port", port).set("runOnStartup", false)
        .set("allowLan", allowLan).set("closeBehavior", "ask");
    Kv core = Kv.create().set("host", host).set("port", port).set("allowLan", allowLan)
        .set("managementSecretConfigured", managementToken != null && !managementToken.isBlank())
        .set("apiKeys", apiKeys)
        .set("debug", boolValue(logs.get("debug"), config.section("debug"), false))
        .set("commercialMode", boolValue(server.get("commercial-mode"), config.section("commercial-mode"), false))
        .set("loggingToFile", boolValue(logs.get("logging-to-file"), config.section("logging-to-file"), false))
        .set("logsMaxTotalSizeMb", longValue(logs.get("logs-max-total-size-mb"), config.section("logs-max-total-size-mb"), 0))
        .set("errorLogsMaxFiles", longValue(logs.get("error-logs-max-files"), config.section("error-logs-max-files"), 10))
        .set("usageStatisticsEnabled", boolValue(usage.get("usage-statistics-enabled"), config.section("usage-statistics-enabled"), true))
        .set("redisUsageQueueRetentionSeconds", longValue(usage.get("redis-usage-queue-retention-seconds"), config.section("redis-usage-queue-retention-seconds"), 60))
        .set("routingStrategy", ProxyJson.text(routing, "strategy", settings.routing == null ? "round-robin" : settings.routing))
        .set("proxyUrl", proxyUrl == null ? "" : proxyUrl)
        .set("proxyOverride", true)
        .set("routingSessionAffinity", boolValue(routing.get("session-affinity"), null, false))
        .set("routingSessionAffinityTtl", ProxyJson.text(routing, "session-affinity-ttl", ""))
        .set("disableCooling", boolValue(cooldown.get("disable-cooling"), config.section("disable-cooling"), false))
        .set("requestRetry", longValue(retry.get("request-retry"), config.section("request-retry"), 3))
        .set("maxRetryCredentials", longValue(retry.get("max-retry-credentials"), config.section("max-retry-credentials"), 0))
        .set("maxRetryInterval", longValue(retry.get("max-retry-interval"), config.section("max-retry-interval"), 30))
        .set("streamingBootstrapRetries", longValue(streaming.get("bootstrap-retries"), legacyStreaming.get("bootstrap-retries"), 0));
    Kv tls = Kv.create()
        .set("enabled", boolValue(tlsConfig.get("enable"), tlsConfig.get("enabled"), false))
        .set("cert", ProxyJson.text(tlsConfig, "cert", ""))
        .set("key", ProxyJson.text(tlsConfig, "key", ""));
    return TioRequestContext.getResponse().respond(RespBodyVo.ok(Kv.create()
        .set("gui", gui).set("core", core).set("tls", tls).set("version", "web")));
  }

  private boolean boolValue(Object primary, Object fallback, boolean defaultValue) {
    Object value = primary != null ? primary : fallback;
    if (value instanceof Boolean bool) {
      return bool;
    }
    if (value instanceof String text && !text.isBlank()) {
      return Boolean.parseBoolean(text.trim());
    }
    return defaultValue;
  }

  private long longValue(Object primary, Object fallback, long defaultValue) {
    Object value = primary != null ? primary : fallback;
    if (value instanceof Number number) {
      return number.longValue();
    }
    if (value instanceof String text && !text.isBlank()) {
      try {
        return Long.parseLong(text.trim());
      } catch (NumberFormatException ignored) {
      }
    }
    return defaultValue;
  }

  private String requestedHost(HttpRequest request) {
    String header = request.getHeader("host");
    if (header == null || header.isBlank()) {
      return "127.0.0.1";
    }
    String value = header.trim();
    if (value.startsWith("[")) {
      int end = value.indexOf(']');
      return end > 0 ? value.substring(0, end + 1) : value;
    }
    int colon = value.indexOf(':');
    return colon > 0 ? value.substring(0, colon) : value;
  }
}
