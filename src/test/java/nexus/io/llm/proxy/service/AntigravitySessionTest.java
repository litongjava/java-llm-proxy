package nexus.io.llm.proxy.service;

import static org.junit.Assert.*;

import java.util.HashMap;
import java.util.Map;
import com.jfinal.kit.Kv;
import nexus.io.llm.proxy.model.Provider;
import nexus.io.tio.http.common.HttpRequest;
import org.junit.Test;

public class AntigravitySessionTest {
  private static HttpRequest request(Map<String, String> headers) {
    HttpRequest request = new HttpRequest();
    request.setHeaders(new HashMap<>(headers));
    return request;
  }

  @Test
  public void usesDclOnlyAsRoutingFallback() {
    HttpRequest dcl = request(Map.of("x-dcl-session-id", "chat-1", "x-dcl-request-kind", "turn"));
    assertEquals("chat-1", ProxyService.session(dcl, Kv.create()));
    Kv payload = Kv.create().set("metadata", Map.of("session_id", "explicit"));
    assertEquals("explicit", ProxyService.session(dcl, payload));
    assertEquals("header", ProxyService.session(request(Map.of("x-session-id", "header", "x-dcl-session-id", "log")), payload));
    assertNull(ProxyService.session(request(Map.of("x-dcl-session-id", " ")), Kv.create()));
  }

  @Test
  public void auxiliaryAndOperatorRequestsDoNotShareTheSupervisorSession() {
    assertNull(ProxyService.session(request(Map.of("x-dcl-session-id", "main", "x-dcl-request-kind", "title")), Kv.create()));
    HttpRequest operator = request(Map.of("x-dcl-session-id", "main", "x-dcl-role", "operator", "x-dcl-turn-id", "turn-1"));
    assertNull(ProxyService.session(operator, Kv.create()));
    assertEquals("main", ProxyService.issuerSession(operator, ProxyService.session(operator, Kv.create())));
  }

  private static Provider account(String id) {
    Provider provider = new Provider();
    provider.id = id;
    provider.authType = "oauth";
    provider.protocol = "gemini";
    provider.upstreamType = "antigravity";
    provider.metadata.set("project_id", "test-project");
    return provider;
  }

  private static Kv generate(Provider provider, String session, String endpoint) {
    Kv body = ProxyJson.parse("""
        {"contents":[{"role":"user","parts":[{"text":"hello"}]}],"labels":{"other":"kept"}}
        """);
    body.set("sessionId", session);
    return new OAuthTransportService().payload(provider, body, "gemini-test", endpoint);
  }

  @Test
  public void scopesCascadeAndSignedFnvSessionToTheSelectedAccount() {
    Provider first = account("account-a");
    Kv once = generate(first, "chat-1", ":generateContent");
    Kv again = generate(first, "chat-1", ":streamGenerateContent");
    Kv request = ProxyJson.object(once.get("request"));
    assertEquals("-5149953066415454751", request.getStr("sessionId"));
    assertEquals(Map.of("cascade_id", "85285baf-a2ea-3a6a-bf4f-32b3593c6bde", "other", "kept"), request.get("labels"));
    assertEquals(request, again.get("request"));
    assertNotEquals(once.get("requestId"), again.get("requestId"));
    Kv other = ProxyJson.object(generate(account("account-b"), "chat-1", ":generateContent").get("request"));
    assertEquals("2425578567558065696", other.getStr("sessionId"));
    assertNotEquals(request.get("labels"), other.get("labels"));
    assertNotEquals(request, generate(first, "chat-2", ":generateContent").get("request"));
  }

  @Test
  public void dclHeaderWinsWithoutMutatingTheInputOnRetry() {
    Kv body = ProxyJson.parse("""
        {"contents":[],"tools":[],"sessionId":"old","labels":{"cascade_id":"old","extra":"kept"}}
        """);
    String session = ProxyService.session(request(Map.of("x-dcl-session-id", "chat-1")), body);
    OAuthTransportService transport = new OAuthTransportService();
    Kv first = ProxyJson.object(transport.payload(account("account-a"), body, "m", ":streamGenerateContent", session).get("request"));
    assertEquals("-5149953066415454751", first.getStr("sessionId"));
    assertEquals(Map.of("cascade_id", "85285baf-a2ea-3a6a-bf4f-32b3593c6bde", "extra", "kept"), first.get("labels"));
    assertSame(body.get("contents"), first.get("contents"));
    assertSame(body.get("tools"), first.get("tools"));
    assertEquals("old", body.getStr("sessionId"));
    assertEquals("old", ProxyJson.object(body.get("labels")).getStr("cascade_id"));
    Kv retry = ProxyJson.object(transport.payload(account("account-b"), body, "m", ":generateContent", session).get("request"));
    assertEquals("2425578567558065696", retry.getStr("sessionId"));
  }

  @Test
  public void onlyAntigravityGenerationWithAnIdentityGetsSessionFields() {
    OAuthTransportService transport = new OAuthTransportService();
    Provider provider = account("account-a");
    Kv body = Kv.create().set("contents", java.util.List.of());
    assertEquals(body, transport.payload(provider, body, "m", ":generateContent").get("request"));
    assertEquals(body, transport.payload(provider, body, "m", ":countTokens", "chat-1").get("request"));
    body.set("labels", Map.of("cascade_id", "chat-1"));
    Kv nested = ProxyJson.object(transport.payload(provider, body, "m", ":generateContent").get("request"));
    assertEquals("-5149953066415454751", nested.getStr("sessionId"));
    provider.upstreamType = "vertex";
    assertSame(body, transport.payload(provider, body, "m", ":generateContent", "chat-1"));
    provider.authType = "api-key";
    assertSame(body, transport.payload(provider, body, "m", ":streamGenerateContent", "chat-1"));
    assertFalse(body.containsKey("sessionId"));
  }
}
