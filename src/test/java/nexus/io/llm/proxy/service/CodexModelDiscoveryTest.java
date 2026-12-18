package nexus.io.llm.proxy.service;

import static org.junit.Assert.*;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import com.jfinal.kit.Kv;
import com.sun.net.httpserver.HttpServer;
import nexus.io.llm.proxy.model.Provider;
import nexus.io.tio.utils.environment.EnvUtils;
import nexus.io.tio.utils.json.JsonUtils;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class CodexModelDiscoveryTest {
  @Rule public TemporaryFolder folder = new TemporaryFolder();
  private final String config = EnvUtils.get("proxy.config");
  private final String auth = EnvUtils.get("proxy.auth-dir");
  private final String data = EnvUtils.get("proxy.data-dir");
  private final AtomicInteger calls = new AtomicInteger();
  private final CountDownLatch secondRequest = new CountDownLatch(1);
  private volatile long delayMillis;
  private HttpServer server;
  private Path file;
  private Kv credential;
  private volatile String response = """
      {"models":[{"slug":"gpt-test-new","display_name":"New","context_window":272000,
        "input_modalities":["text","image"],"visibility":"list","model_messages":"private instructions"},
        {"slug":"gpt-test-new"},{"slug":"internal","visibility":"hide"},{"slug":" "}]}
      """;

  @Before
  public void start() throws Exception {
    Path root = folder.getRoot().toPath();
    Path yaml = Files.writeString(root.resolve("config.yaml"), "plugins: {enabled: false}\nrequests: {proxy-url: direct}\n");
    file = folder.newFolder("auth").toPath().resolve("codex.json");
    EnvUtils.set("proxy.config", yaml.toString());
    EnvUtils.set("proxy.auth-dir", file.getParent().toString());
    EnvUtils.set("proxy.data-dir", root.toString());
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/codex/models", exchange -> {
      if (calls.incrementAndGet() == 2) { secondRequest.countDown(); }
      if (delayMillis > 0) {
        try { Thread.sleep(delayMillis); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); return; }
      }
      var headers = exchange.getRequestHeaders();
      boolean valid = "GET".equals(exchange.getRequestMethod()) && exchange.getRequestURI().getQuery().matches("client_version=.+")
          && "Bearer fixture-token".equals(headers.getFirst("Authorization")) && "fixture-account".equals(headers.getFirst("ChatGPT-Account-Id"))
          && "codex_cli_rs".equals(headers.getFirst("originator")) && "application/json".equals(headers.getFirst("Accept"));
      byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
      exchange.sendResponseHeaders(valid ? 200 : 401, bytes.length);
      try (var out = exchange.getResponseBody()) { out.write(bytes); }
    });
    server.start();
    credential = Kv.create().set("type", "codex").set("access_token", "fixture-token").set("account_id", "fixture-account")
        .set("base_url", "http://127.0.0.1:" + server.getAddress().getPort() + "/codex/");
    Files.writeString(file, JsonUtils.toJson(credential));
  }

  @After
  public void stop() {
    server.stop(0);
    EnvUtils.set("proxy.config", config);
    EnvUtils.set("proxy.auth-dir", auth);
    EnvUtils.set("proxy.data-dir", data);
  }

  @Test
  public void firstRouteAndAccountListingShareOfficialCatalog() throws Exception {
    Provider codex = new CredentialProviderService().providers().getFirst();
    assertEquals("gpt-test-new", new ModelRoutingService().resolve(codex, "gpt-test-new"));
    assertEquals(List.of("gpt-test-new", "gpt-live-1-codex", "gpt-image-2"), codex.models);
    List<?> listed = ProxyJson.list(new ModelCatalogService().credentialModels("codex.json").get("models"));
    assertEquals(codex.models, listed.stream().map(item -> ProxyJson.object(item).getStr("id")).toList());
    Kv model = ProxyJson.object(listed.getFirst());
    assertEquals("New", model.getStr("display_name"));
    assertEquals(272000, ProxyJson.number(model, "context_length", 0));
    assertEquals(List.of("text", "image"), model.get("supportedInputModalities"));
    assertFalse(model.containsKey("model_messages"));
    assertFalse(ProxyJson.parse(Files.readString(file)).containsKey("models"));
    assertEquals(1, calls.get());
  }

  @Test
  public void coldDiscoveryAcceptsAResponseSlowerThanFiveSeconds() throws Exception {
    delayMillis = 5500;
    List<Kv> models = new CodexModelService().models("codex.json", credential);
    assertEquals(List.of("gpt-test-new"), models.stream().map(model -> model.getStr("id")).toList());
  }

  @Test
  public void explicitModelsDoNotTriggerDiscovery() throws Exception {
    Files.writeString(file, JsonUtils.toJson(credential.set("models", List.of("manual"))));
    new CodexModelService().warmUp();
    assertEquals(List.of("manual", "gpt-image-2"), new CredentialProviderService().providers().getFirst().models);
    assertEquals(2, ProxyJson.list(new ModelCatalogService().credentialModels("codex.json").get("models")).size());
    assertEquals(0, calls.get());
  }

  @Test
  public void restartUsesLastGoodCatalogAcrossTokenRotationButNotAcrossAccounts() throws Exception {
    CodexModelService first = new CodexModelService();
    List<Kv> expected = first.models("codex.json", credential);
    assertEquals("gpt-test-new", expected.getFirst().getStr("id"));
    Path cache;
    try (var files = Files.list(folder.getRoot().toPath().resolve("codex-models"))) {
      cache = files.findFirst().orElseThrow();
    }
    String saved = Files.readString(cache);
    assertFalse(saved.contains("fixture-token"));
    assertFalse(saved.contains("fixture-account"));
    assertFalse(saved.contains("private instructions"));
    CodexModelService restarted = new CodexModelService();
    Kv rotated = Kv.create().set(credential).set("access_token", "invalid");
    assertEquals(expected, restarted.models("codex.json", rotated));
    assertTrue(secondRequest.await(5, TimeUnit.SECONDS));
    assertTrue(restarted.models("codex.json", Kv.create().set(rotated).set("account_id", "other")).isEmpty());
    assertEquals(expected, restarted.models("codex.json", rotated));
    assertEquals(saved, Files.readString(cache));
    assertEquals(3, calls.get());
  }

  @Test
  public void invalidCatalogBacksOffAndRetriesWithoutRestart() throws Exception {
    class ClockedCatalog extends CodexModelService {
      long time;
      @Override long now() { return time; }
    }
    ClockedCatalog service = new ClockedCatalog();
    String valid = response;
    response = "{\"models\":[{\"slug\":\"\"}]}";
    assertTrue(service.models("codex.json", credential).isEmpty());
    response = valid;
    service.time = 29000;
    assertTrue(service.models("codex.json", credential).isEmpty());
    assertEquals(1, calls.get());
    service.time = 31000;
    assertEquals("gpt-test-new", service.models("codex.json", credential).getFirst().getStr("id"));
    assertEquals(2, calls.get());
  }

  @Test
  public void coldOutageFallsBackToExistingCatalog() throws Exception {
    response = "{\"models\":[]}";
    Provider codex = new CredentialProviderService().providers().getFirst();
    assertTrue(codex.models.contains("gpt-6.1-terra"));
    assertEquals(1, calls.get());
  }
}
