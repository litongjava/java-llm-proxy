package nexus.io.llm.proxy.service;

import static org.junit.Assert.*;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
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

public class AntigravityModelDiscoveryTest {
  @Rule public TemporaryFolder folder = new TemporaryFolder();
  private final String config = EnvUtils.get("proxy.config");
  private final String auth = EnvUtils.get("proxy.auth-dir");
  private final AtomicInteger calls = new AtomicInteger();
  private HttpServer server;
  private Path file;
  private Kv credential;
  private volatile String response = """
      {"defaultAgentModelId":"gemini-4-neon-high","models":{
        "gemini-3-flash":{"displayName":"Gemini 3 Flash"},
        "gemini-4-neon-high":{"displayName":"Gemini 4 Neon (High)","maxTokens":1000000,
          "supportsImages":true,"quotaInfo":{"remainingFraction":0.5}},
        "private":{"isInternal":true},"unavailable":{"available":false},"hidden":{"visibility":"PRIVATE"},
        "disabled":{"disabled":true},"bad/id":{}}}
      """;

  @Before
  public void start() throws Exception {
    Path yaml = Files.writeString(folder.getRoot().toPath().resolve("config.yaml"),
        "plugins: {enabled: false}\nrequests: {proxy-url: direct}\n");
    file = folder.newFolder("auth").toPath().resolve("antigravity.json");
    EnvUtils.set("proxy.config", yaml.toString());
    EnvUtils.set("proxy.auth-dir", file.getParent().toString());
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/v1internal:fetchAvailableModels", exchange -> {
      calls.incrementAndGet();
      var headers = exchange.getRequestHeaders();
      Kv body = ProxyJson.parseBytes(exchange.getRequestBody().readAllBytes());
      boolean valid = "POST".equals(exchange.getRequestMethod()) && "aicode-consumers".equals(body.get("project"))
          && "Bearer fixture-token".equals(headers.getFirst("Authorization"))
          && "application/json".equals(headers.getFirst("Content-Type"))
          && headers.getFirst("User-Agent").startsWith("antigravity/hub/")
          && headers.getFirst("X-Goog-Api-Key") == null && headers.getFirst("X-Goog-Api-Client") == null;
      byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
      exchange.sendResponseHeaders(valid ? 200 : 401, bytes.length);
      try (var output = exchange.getResponseBody()) { output.write(bytes); }
    });
    server.start();
    credential = Kv.create().set("type", "antigravity").set("access_token", "fixture-token")
        .set("project_id", "aicode-consumers").set("email", "one@example.test")
        .set("base_url", "http://127.0.0.1:" + server.getAddress().getPort() + "/v1internal/");
    Files.writeString(file, JsonUtils.toJson(credential));
  }

  @After
  public void stop() {
    server.stop(0);
    EnvUtils.set("proxy.config", config);
    EnvUtils.set("proxy.auth-dir", auth);
  }

  @Test
  public void accountPickerAndRoutingUseTheSameGoogleCatalog() throws Exception {
    Provider account = new CredentialProviderService().providers().getFirst();
    ModelRoutingService routing = new ModelRoutingService();
    assertNull(routing.resolve(account, "gemini-4-argon-high"));
    assertEquals("gemini-4-neon-high", routing.resolve(account, "gemini-4-neon-high"));
    assertEquals(List.of("gemini-4-neon-high", "gemini-3-flash"), account.models);
    List<?> listed = ProxyJson.list(new ModelCatalogService().credentialModels("antigravity.json").get("models"));
    assertEquals(account.models, listed.stream().map(item -> ProxyJson.object(item).getStr("id")).toList());
    Kv model = ProxyJson.object(listed.getFirst());
    assertEquals("Gemini 4 Neon (High)", model.getStr("display_name"));
    assertEquals(1000000, ProxyJson.number(model, "context_length", 0));
    assertFalse(model.containsKey("quotaInfo"));
    assertEquals(1, calls.get());
    assertFalse(ProxyJson.parse(Files.readString(file)).containsKey("models"));
  }

  @Test
  public void replacingAccountWithSameConsumerProjectCannotReuseModels() throws Exception {
    CredentialProviderService service = new CredentialProviderService();
    assertTrue(service.providers().getFirst().models.contains("gemini-4-neon-high"));
    response = "{\"models\":{}}";
    Files.writeString(file, JsonUtils.toJson(credential.set("email", "two@example.test")));
    assertTrue(service.providers().getFirst().models.isEmpty());
    assertEquals(2, calls.get());
  }

  @Test
  public void failedFirstLookupBacksOffAndRetries() throws Exception {
    class ClockedCatalog extends AntigravityModelService {
      long time;
      @Override long now() { return time; }
    }
    ClockedCatalog service = new ClockedCatalog();
    String valid = response;
    response = "{\"error\":{\"code\":503}}";
    assertNull(service.models("antigravity.json", credential));
    response = valid;
    service.time = 29000;
    assertNull(service.models("antigravity.json", credential));
    assertEquals(1, calls.get());
    service.time = 31000;
    assertEquals("gemini-4-neon-high", service.models("antigravity.json", credential).getFirst().getStr("id"));
    assertEquals(2, calls.get());
  }

  @Test
  public void explicitModelsBypassDiscovery() throws Exception {
    Files.writeString(file, JsonUtils.toJson(credential.set("models", List.of("manual"))));
    assertEquals(List.of("manual"), new CredentialProviderService().providers().getFirst().models);
    assertEquals(0, calls.get());
  }
}
