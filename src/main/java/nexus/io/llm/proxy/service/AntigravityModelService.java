package nexus.io.llm.proxy.service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import com.jfinal.kit.Kv;
import nexus.io.chat.UniChatClient;
import nexus.io.jfinal.aop.Aop;
import nexus.io.tio.utils.json.JsonUtils;
import okhttp3.MediaType;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class AntigravityModelService {
  private static final Logger log = LoggerFactory.getLogger(AntigravityModelService.class);
  private static final int MAX_BYTES = 8 * 1024 * 1024;
  private static final Pattern MODEL_ID = Pattern.compile("[a-z0-9_.-]{1,256}");
  private final Map<String, Catalog> catalogs = new ConcurrentHashMap<>();

  private static class Catalog {
    volatile List<Kv> models;
    volatile long nextAttempt;
    CompletableFuture<List<Kv>> request;
  }

  List<Kv> models(String name, Kv credential) throws Exception {
    CredentialService credentials = Aop.get(CredentialService.class);
    String token = credentials.accessToken(credential);
    if (name == null || Boolean.TRUE.equals(credential.get("disabled")) || !ProxyJson.list(credential.get("models")).isEmpty()
        || (token == null && ProxyJson.text(credential, "refresh_token", null) == null)) { return null; }
    String base = CredentialProviderService.apiBaseUrl("antigravity", credential, AntigravityTransportService.BASE_URL);
    // Consumer accounts share the same project ID. A replaced credential must not inherit another account's models.
    String identity = credentials.index(JsonUtils.toJson(new Object[] {name, base, credential.get("project_id"),
        ProxyJson.text(credential, "email", token == null ? credential.getStr("refresh_token") : token)}));
    Catalog catalog = catalogs.computeIfAbsent(identity, key -> new Catalog());
    CompletableFuture<List<Kv>> pending;
    synchronized (catalog) {
      if (catalog.request == null || (catalog.request.isDone() && now() >= catalog.nextAttempt)) {
        catalog.request = CompletableFuture.supplyAsync(() -> refresh(catalog, name, base, credential, token), Thread::startVirtualThread);
      }
      pending = catalog.request;
    }
    // The first lookup waits for Google. Later lookups can use the last good listing while it refreshes.
    return catalog.models == null ? pending.join() : catalog.models;
  }

  long now() { return System.currentTimeMillis(); }

  private List<Kv> refresh(Catalog catalog, String name, String base, Kv credential, String token) {
    try {
      if (token == null || CredentialService.refreshDue(credential, Instant.now())) {
        CredentialService credentials = Aop.get(CredentialService.class);
        Kv current = credentials.refreshed(name, token == null);
        if (!"antigravity".equals(current.getStr("type")) || !Objects.equals(current.get("email"), credential.get("email"))
            || !Objects.equals(current.get("project_id"), credential.get("project_id"))
            || !base.equals(CredentialProviderService.apiBaseUrl("antigravity", current, AntigravityTransportService.BASE_URL))) {
          throw new IOException("Credential changed");
        }
        credential = current;
        token = credentials.accessToken(current);
      }
      if (token == null) { throw new IOException("Missing Google access token"); }
      catalog.models = fetch(base, credential, token);
      catalog.nextAttempt = now() + (catalog.models.isEmpty() ? TimeUnit.SECONDS.toMillis(30) : TimeUnit.MINUTES.toMillis(15));
    } catch (Exception error) {
      catalog.nextAttempt = now() + TimeUnit.SECONDS.toMillis(30);
      log.warn("Antigravity model discovery failed ({}); retaining the last catalog", error.getClass().getSimpleName());
    }
    return catalog.models;
  }

  private List<Kv> fetch(String base, Kv credential, String token) throws Exception {
    Kv body = Kv.create();
    String project = ProxyJson.text(credential, "project_id", null);
    if (project != null) { body.set("project", project); }
    Request request = new Request.Builder().url(base + ":fetchAvailableModels")
        .header("Authorization", "Bearer " + token).header("User-Agent", AntigravityTransportService.userAgent(credential))
        .post(RequestBody.create(JsonUtils.toJson(body).getBytes(StandardCharsets.UTF_8), MediaType.get("application/json"))).build();
    ManagementHttpService http = Aop.get(ManagementHttpService.class);
    String proxy = ProxyJson.text(credential, "proxy_url", ProxyJson.text(credential, "proxy-url", http.configuredProxy()));
    try (Response response = UniChatClient.execute(http.client(proxy, 10), request)) {
      if (response.code() == 401 || response.code() == 403) { return List.of(); }
      if (!response.isSuccessful() || response.body() == null) { throw new IOException("Google model discovery failed"); }
      byte[] bytes = response.body().byteStream().readNBytes(MAX_BYTES + 1);
      if (bytes.length > MAX_BYTES) { throw new IOException("Google model catalog too large"); }
      Kv data = ProxyJson.parseBytes(bytes);
      if (data.get("error") != null || !(data.get("models") instanceof Map<?, ?> models)) {
        throw new IOException("Missing Google model catalog");
      }
      List<Kv> result = new ArrayList<>();
      for (var entry : models.entrySet()) {
        String id = entry.getKey().toString();
        if (!MODEL_ID.matcher(id).matches() || !(entry.getValue() instanceof Map<?, ?> raw) || !available(raw)) { continue; }
        if ("aicode-consumers".equals(project) && (id.startsWith("gemini-pro-orchestrator") || id.equals("gemini-flash-worker-agy"))) { continue; }
        Kv model = Kv.create().set("id", id).set("object", "model").set("owned_by", "antigravity")
            .set("display_name", raw.get("displayName") instanceof String display ? display : id);
        if (raw.get("maxTokens") instanceof Number size) { model.set("context_length", size); }
        if (raw.get("maxOutputTokens") instanceof Number limit) { model.set("max_completion_tokens", limit); }
        if (Boolean.TRUE.equals(raw.get("supportsImages"))) { model.set("supportedInputModalities", List.of("text", "image")); }
        if (id.equals(data.get("defaultAgentModelId"))) { result.addFirst(model); }
        else { result.add(model); }
      }
      return List.copyOf(result);
    }
  }

  private static boolean available(Map<?, ?> model) {
    for (String key : List.of("disabled", "isInternal", "is_internal", "internal", "internalOnly", "internal_only")) {
      if (model.get(key) != null && !Boolean.FALSE.equals(model.get(key))) { return false; }
    }
    for (String key : List.of("authorized", "available", "enabled", "isEnabled", "is_enabled", "public", "isPublic", "is_public")) {
      if (model.get(key) != null && !Boolean.TRUE.equals(model.get(key))) { return false; }
    }
    return !(model.get("visibility") instanceof String visibility) || visibility.isBlank()
        || List.of("PUBLIC", "AUTHORIZED").contains(visibility.trim().toUpperCase(Locale.ROOT));
  }
}
