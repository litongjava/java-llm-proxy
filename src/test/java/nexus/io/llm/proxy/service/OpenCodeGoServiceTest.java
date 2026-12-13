package nexus.io.llm.proxy.service;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import com.jfinal.kit.Kv;
import nexus.io.llm.proxy.model.Provider;
import org.junit.Test;
import static org.junit.Assert.*;

public class OpenCodeGoServiceTest {
  @Test public void makesRootObjectConstraintExplicitWithoutDroppingToolAlternatives() {
    for (String union : List.of("oneOf", "anyOf")) {
      Kv parameters = Kv.create().set("type", "object").set("additionalProperties", false)
          .set(union, List.of(Map.of("required", List.of("url")), Map.of("type", "object", "required", List.of("urls"))))
          .set("properties", Map.of("url", Map.of("anyOf", List.of(Map.of("type", "string"), Map.of("type", "null")))));
      Kv tool = Kv.create().set("type", "function").set("name", "WebFetch").set("parameters", parameters);
      Kv payload = Kv.create().set("model", "grok-4.7").set("tools", List.of(tool, Map.of("type", "web_search")));
      OpenCodeGoService.prepareTools(payload);
      List<?> tools = ProxyJson.list(payload.get("tools"));
      Kv schema = ProxyJson.object(ProxyJson.object(tools.getFirst()).get("parameters"));
      assertEquals(List.of(Map.of("type", "object", "required", List.of("url")),
          Map.of("type", "object", "required", List.of("urls"))), schema.get(union));
      assertEquals(parameters.get("properties"), schema.get("properties"));
      assertEquals(false, schema.get("additionalProperties"));
      assertEquals(Map.of("type", "web_search"), tools.getLast());
      assertEquals(Map.of("required", List.of("url")), ProxyJson.list(parameters.get(union)).getFirst());
    }
  }

  @Test public void leavesOtherEndpointsAndModelsAlone() {
    Provider provider = new Provider();
    provider.baseUrl = "https://opencode.ai/inference/go/openai/v1";
    assertTrue(OpenCodeGoService.supports(provider, "/responses"));
    assertFalse(OpenCodeGoService.supports(provider, "/chat/completions"));
    provider.baseUrl = "https://example.org/inference/go/openai/v1";
    assertFalse(OpenCodeGoService.supports(provider, "/responses"));
    List<?> tools = List.of(Map.of("type", "function"));
    Kv payload = Kv.create().set("model", "deepseek-v4.1-flash").set("tools", tools);
    OpenCodeGoService.prepareTools(payload);
    assertSame(tools, payload.get("tools"));
  }

  @Test public void classifiesOnlyTheGoModelErrorAndPreservesTheMessage() {
    byte[] body = """
        {"error":{"type":"server_error","message":"Model unknown isn't included in OpenCode Go. See the models."}}
        """.getBytes(StandardCharsets.UTF_8);
    Kv result = ProxyJson.parse(new String(OpenCodeGoService.modelError(body, "unknown"), StandardCharsets.UTF_8));
    assertEquals(Map.of("type", "server_error", "code", "model_not_found",
        "message", "Model unknown isn't included in OpenCode Go. See the models."), result.get("error"));
    assertSame(body, OpenCodeGoService.modelError(body, "other"));
    byte[] unrelated = "{\"error\":\"invalid schema\"}".getBytes(StandardCharsets.UTF_8);
    assertSame(unrelated, OpenCodeGoService.modelError(unrelated, "unknown"));
  }
}
