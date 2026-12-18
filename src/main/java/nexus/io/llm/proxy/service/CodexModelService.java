package nexus.io.llm.proxy.service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import com.jfinal.kit.Kv;
import nexus.io.chat.UniChatClient;
import nexus.io.jfinal.aop.Aop;
import nexus.io.llm.proxy.model.CredentialInfo;
import nexus.io.tio.utils.environment.EnvUtils;
import nexus.io.tio.utils.json.JsonUtils;
import okhttp3.HttpUrl;
import okhttp3.Request;
import okhttp3.Response;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class CodexModelService {
  static final String BASE_URL = "https://chatgpt.com/backend-api/codex";
  private static final Logger log = LoggerFactory.getLogger(CodexModelService.class);
  private static final int MAX_BYTES = 4 * 1024 * 1024;
  private final Map<Path, Catalog> catalogs = new ConcurrentHashMap<>();

  private static class Catalog {
    volatile List<Kv> models = List.of();
    volatile long nextAttempt;
    CompletableFuture<List<Kv>> request;

    Catalog(Path file) {
      try {
        if (Files.isRegularFile(file) && Files.size(file) <= MAX_BYTES) {
          List<?> saved = ProxyJson.list(ProxyJson.parse(Files.readString(file)).get("models"));
          models = saved.stream().map(ProxyJson::object).filter(model -> model.get("id") instanceof String id && !id.isBlank()).toList();
        }
      } catch (Exception error) { log.warn("Ignoring unreadable Codex model cache"); }
    }
  }

  public void warmUp() {
    try {
      NativePlugin plugin = Aop.get(PluginService.class).provider("codex", true);
      if (plugin != null && plugin.supports("model_provider")) { return; }
      CredentialService credentials = Aop.get(CredentialService.class);
      for (CredentialInfo info : credentials.list()) {
        if (!"codex".equals(info.type) || info.disabled || info.unavailable) { continue; }
        try {
          discover(info.name, credentials.read(info.name));
        } catch (Exception error) { log.warn("Cannot prefetch Codex models for one credential"); }
      }
    } catch (Exception error) { log.warn("Cannot prefetch Codex models; will retry on demand"); }
  }

  List<Kv> models(String name, Kv credential) throws Exception {
    return discover(name, credential).join();
  }

  private CompletableFuture<List<Kv>> discover(String name, Kv credential) throws Exception {
    String token = ProxyJson.text(credential, "access_token", null);
    if (!"codex".equals(credential.getStr("type")) || Boolean.TRUE.equals(credential.get("disabled"))
        || !ProxyJson.list(credential.get("models")).isEmpty() || ProxyJson.list(credential.get("excluded_models")).contains("*")
        || ProxyJson.list(credential.get("excluded-models")).contains("*")
        || (token == null && ProxyJson.text(credential, "refresh_token", null) == null)) {
      return CompletableFuture.completedFuture(List.of());
    }
    String base = CredentialProviderService.apiBaseUrl("codex", credential, BASE_URL);
    // Keep the snapshot across token rotation, but never share it across accounts or upstreams.
    String identity = ProxyJson.text(credential, "account_id", token == null ? credential.getStr("refresh_token") : token);
    String key = Aop.get(CredentialService.class).index(JsonUtils.toJson(new Object[] {
        name, base, identity, credential.get("email"), credential.get("plan_type")}));
    Path file = Path.of(EnvUtils.get("proxy.data-dir", "data"), "codex-models", key + ".json");
    Catalog catalog = catalogs.computeIfAbsent(file, Catalog::new);
    synchronized (catalog) {
      if (catalog.request == null || (catalog.request.isDone() && now() >= catalog.nextAttempt)) {
        catalog.request = CompletableFuture.supplyAsync(() -> refresh(catalog, file, base, name, credential), Thread::startVirtualThread);
      }
      // Only a cold start waits for discovery. Concurrent first requests join the same fetch.
      return catalog.models.isEmpty() ? catalog.request : CompletableFuture.completedFuture(catalog.models);
    }
  }

  long now() { return System.currentTimeMillis(); }

  private List<Kv> refresh(Catalog catalog, Path file, String base, String name, Kv credential) {
    try {
      boolean missingToken = ProxyJson.text(credential, "access_token", null) == null;
      if (missingToken || CredentialService.refreshDue(credential, Instant.now())) {
        Kv refreshed = Aop.get(CredentialService.class).refreshed(name, missingToken);
        // The credential file may have been replaced while the background task was queued.
        if (!"codex".equals(refreshed.getStr("type")) || !Objects.equals(credential.get("account_id"), refreshed.get("account_id"))
            || !base.equals(CredentialProviderService.apiBaseUrl("codex", refreshed, BASE_URL))) {
          throw new IOException("Codex credential changed");
        }
        credential = refreshed;
      }
      List<Kv> models = fetch(base, credential);
      if (models.isEmpty()) { throw new IOException("No visible Codex models"); }
      catalog.models = models;
      catalog.nextAttempt = now() + TimeUnit.MINUTES.toMillis(30);
      try {
        Files.createDirectories(file.getParent());
        Path temp = Files.createTempFile(file.getParent(), "models-", ".tmp");
        try {
          Files.writeString(temp, JsonUtils.toJson(Kv.create().set("models", models)));
          Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(temp); }
      } catch (IOException error) { log.warn("Cannot persist Codex model cache; keeping models in memory"); }
    } catch (Exception error) {
      catalog.nextAttempt = now() + TimeUnit.SECONDS.toMillis(30);
      log.warn("Codex model discovery failed ({}); retaining the last valid catalog", error.getClass().getSimpleName());
    }
    return catalog.models;
  }

  private List<Kv> fetch(String base, Kv credential) throws Exception {
    String version = EnvUtils.get("proxy.oauth.codex.client-version", "0.177.4");
    HttpUrl url = HttpUrl.get(base).newBuilder().addPathSegment("models").addQueryParameter("client_version", version).build();
    Request.Builder request = new Request.Builder().url(url);
    ProxyJson.object(credential.get("headers")).forEach((key, value) -> {
      if (!HeaderService.transport(key.toString())) { request.header(key.toString(), value.toString()); }
    });
    request.header("Authorization", "Bearer " + credential.getStr("access_token")).header("Accept", "application/json")
        .header("originator", "codex_cli_rs").header("User-Agent", "codex_cli_rs/" + version);
    String account = ProxyJson.text(credential, "account_id", null);
    if (account != null) { request.header("ChatGPT-Account-Id", account); }
    ManagementHttpService http = Aop.get(ManagementHttpService.class);
    String proxy = ProxyJson.text(credential, "proxy_url", ProxyJson.text(credential, "proxy-url", http.configuredProxy()));
    try (Response response = UniChatClient.execute(http.client(proxy, 15), request.build())) {
      if (!response.isSuccessful() || response.body() == null) { throw new IOException("Codex model discovery failed"); }
      byte[] bytes = response.body().byteStream().readNBytes(MAX_BYTES + 1);
      if (bytes.length > MAX_BYTES) { throw new IOException("Codex catalog too large"); }
      Map<String, Kv> models = new LinkedHashMap<>();
      for (Object value : ProxyJson.list(ProxyJson.parse(new String(bytes, StandardCharsets.UTF_8)).get("models"))) {
        Kv raw = ProxyJson.object(value);
        if (!(raw.get("slug") instanceof String id) || id.isBlank() || !"list".equals(ProxyJson.text(raw, "visibility", "list"))) { continue; }
        // The native response also contains large model-specific instructions. Never publish or cache them.
        Kv model = Kv.create().set("id", id).set("object", "model").set("owned_by", "openai")
            .set("display_name", ProxyJson.text(raw, "display_name", id));
        if (raw.get("context_window") instanceof Number size) { model.set("context_length", size); }
        if (raw.get("input_modalities") instanceof List<?> inputs) { model.set("supportedInputModalities", inputs); }
        models.putIfAbsent(id, model);
      }
      return List.copyOf(models.values());
    }
  }
}
