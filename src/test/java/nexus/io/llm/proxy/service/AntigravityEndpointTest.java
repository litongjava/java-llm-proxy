package nexus.io.llm.proxy.service;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import com.jfinal.kit.Kv;
import nexus.io.llm.proxy.model.Provider;
import nexus.io.tio.http.common.HttpRequest;
import nexus.io.tio.utils.environment.EnvUtils;
import nexus.io.tio.utils.json.JsonUtils;
import okhttp3.Request;
import org.junit.Test;

public class AntigravityEndpointTest {
  private Request generationRequest(Provider provider) {
    Request client = new Request.Builder().url("http://localhost/")
        .header("user-agent", "google-genai-sdk/test").header("x-goog-api-client", "gl-go/test")
        .header("content-type", "application/json; charset=utf-8").header("accept", "text/event-stream")
        .header("X-Goog-User-Project", "local-project").header("X-Dcl-Session-Id", "local-session")
        .header("x-GoOg-Request-Reason", "  test reason  ").addHeader("X-Goog-Request-Reason", "second")
        .header("x-vertex-ai-llm-shared-request-type", "  priority  ")
        .header("x-goog-api-key", "local-proxy-key").build();
    Request.Builder upstream = ProxyService.generationRequest(new HttpRequest(), client.headers(), provider,
        "http://localhost/v1internal:generateContent", "{}", false);
    new OAuthTransportService().httpHeaders(provider, upstream);
    return upstream.build();
  }

  private Provider googleOAuth() {
    Provider provider = new Provider();
    provider.protocol = "gemini";
    provider.authType = "oauth";
    provider.upstreamType = "antigravity";
    provider.apiKey = "oauth-token";
    provider.metadata.set("access_token", provider.apiKey).set("api_key", "google-key");
    return provider;
  }

  @Test
  public void googleOAuthOnlyForwardsNativeHeadersAndBearer() {
    Request request = generationRequest(googleOAuth());
    assertEquals("Bearer oauth-token", request.header("Authorization"));
    assertNull(request.header("X-Goog-Api-Key"));
    assertNull(request.header("X-Goog-Api-Client"));
    assertEquals("test reason", request.header("X-Goog-Request-Reason"));
    assertEquals("priority", request.header("X-Vertex-AI-LLM-Shared-Request-Type"));
    assertEquals(Set.of("Authorization", "User-Agent", "Content-Type", "X-Goog-Request-Reason",
        "X-Vertex-AI-LLM-Shared-Request-Type"), request.headers().names());
  }

  @Test
  public void googleApiKeyCannotSubstituteForOAuthAccessToken() {
    Kv credential = Kv.create().set("type", "antigravity").set("api_key", "google-key");
    CredentialService credentials = new CredentialService();
    assertNull(credentials.accessToken(credential));
    credential.set("token", Kv.create().set("access_token", "nested-token"));
    assertEquals("nested-token", credentials.accessToken(credential));
  }

  @Test
  public void googleOAuthUsesHubAgentAndPlainJson() {
    Request request = generationRequest(googleOAuth());
    assertEquals("antigravity/hub/2.40.0 (aidev_client; os_type=darwin; arch=arm64; cl=1042482837)", request.header("User-Agent"));
    assertEquals("application/json", request.header("Content-Type"));
    assertEquals("application/json", request.body().contentType().toString());
  }

  @Test
  public void googleOAuthRespectsPlatformAndAccountOverrides() {
    String previous = EnvUtils.get("proxy.oauth.antigravity.user-agent-platform");
    try {
      EnvUtils.set("proxy.oauth.antigravity.user-agent-platform", "linux/amd64");
      Provider provider = googleOAuth();
      assertEquals("antigravity/hub/2.40.0 (aidev_client; os_type=linux; arch=amd64; cl=1042482837)",
          generationRequest(provider).header("User-Agent"));
      provider.metadata.set("user_agent", "antigravity/hub/custom google-api-nodejs-client/10.3.0");
      assertEquals("antigravity/hub/custom", generationRequest(provider).header("User-Agent"));
      provider.metadata.set("user_agent", "custom google-api-nodejs-client/10.3.0");
      assertEquals("custom google-api-nodejs-client/10.3.0", generationRequest(provider).header("User-Agent"));
      provider.headers.set("x-goog-api-key", "explicit-key").set("X-Goog-Api-Client", "explicit-client")
          .set("user-agent", "explicit-agent").set("X-Goog-Request-Reason", "account");
      Request request = generationRequest(provider);
      assertEquals("explicit-key", request.header("X-Goog-Api-Key"));
      assertEquals("explicit-client", request.header("X-Goog-Api-Client"));
      assertEquals("explicit-agent", request.header("User-Agent"));
      assertEquals("account", request.header("X-Goog-Request-Reason"));
    } finally {
      EnvUtils.set("proxy.oauth.antigravity.user-agent-platform", previous);
    }
  }

  @Test
  public void vertexOAuthKeepsGeminiClientHeaders() {
    Provider provider = googleOAuth();
    provider.upstreamType = "vertex";
    Request request = generationRequest(provider);
    assertEquals("Bearer oauth-token", request.header("Authorization"));
    assertEquals("gl-go/test", request.header("X-Goog-Api-Client"));
    assertEquals("google-genai-sdk/test", request.header("User-Agent"));
    assertNull(request.header("X-Goog-Api-Key"));
    assertEquals("application/json; charset=utf-8", request.body().contentType().toString());
  }

  @Test
  public void geminiApiKeyReplacesLocalProxyKeyWithoutBearer() {
    Provider provider = new Provider();
    provider.protocol = "gemini";
    provider.apiKey = "google-key";
    Request request = generationRequest(provider);
    assertEquals("google-key", request.header("X-Goog-Api-Key"));
    assertNull(request.header("Authorization"));
  }

  @Test
  public void generationUsesDailyUnlessExplicitlyOverridden() throws Exception {
    Path directory = Files.createTempDirectory("antigravity-endpoint-test");
    Path config = directory.resolve("config.yaml");
    Path credential = directory.resolve("antigravity.json");
    String previousConfig = EnvUtils.get("proxy.config");
    String previousAuth = EnvUtils.get("proxy.auth-dir");
    String previousBase = EnvUtils.get("proxy.oauth.antigravity.api-base-url");
    try {
      Files.writeString(config, "plugins: {enabled: false}\n");
      Files.writeString(credential, "{\"type\":\"antigravity\"}");
      EnvUtils.set("proxy.config", config.toString());
      EnvUtils.set("proxy.auth-dir", directory.toString());
      EnvUtils.set("proxy.oauth.antigravity.api-base-url", null);
      Provider provider = antigravity();
      OAuthTransportService transport = new OAuthTransportService();
      assertEquals("https://daily-cloudcode-pa.googleapis.com/v1internal:generateContent",
          transport.url(provider, "unused", ":generateContent", false));
      assertEquals("https://daily-cloudcode-pa.googleapis.com/v1internal:streamGenerateContent?alt=sse",
          transport.url(provider, "unused", ":streamGenerateContent", true));

      EnvUtils.set("proxy.oauth.antigravity.api-base-url", "http://localhost:18780/configured/v1internal/");
      assertEquals("http://localhost:18780/configured/v1internal", antigravity().baseUrl);
      Files.writeString(credential, JsonUtils.toJson(Kv.create().set("type", "antigravity")
          .set("base_url", "http://localhost:18781/credential/v1internal/")));
      assertEquals("http://localhost:18781/credential/v1internal", antigravity().baseUrl);
    } finally {
      EnvUtils.set("proxy.config", previousConfig);
      EnvUtils.set("proxy.auth-dir", previousAuth);
      EnvUtils.set("proxy.oauth.antigravity.api-base-url", previousBase);
      Files.deleteIfExists(credential);
      Files.deleteIfExists(config);
      Files.deleteIfExists(directory);
    }
  }

  private Provider antigravity() {
    return new CredentialProviderService().providers().stream()
        .filter(provider -> "antigravity".equals(provider.upstreamType)).findFirst().orElseThrow();
  }
}
