package nexus.io.llm.proxy.service;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import com.jfinal.kit.Kv;
import nexus.io.llm.proxy.model.Provider;
import nexus.io.tio.utils.json.JsonUtils;

/** Compatibility for the OpenCode Go Responses endpoint, not other OpenAI gateways. */
final class OpenCodeGoService {
  private OpenCodeGoService() { }

  static boolean supports(Provider provider, String endpoint) {
    return "/responses".equals(endpoint) && "https://opencode.ai/inference/go/openai/v1".equals(provider.baseUrl);
  }

  static void prepareTools(Kv payload) {
    if (!"grok-4.7".equals(payload.get("model")) || !(payload.get("tools") instanceof List<?> tools)) { return; }
    payload.set("tools", tools.stream().map(OpenCodeGoService::objectBranches).toList());
  }

  // Grok checks each root union branch independently. The parent already requires
  // an object, so repeating that constraint preserves required-only alternatives.
  private static Object objectBranches(Object value) {
    Kv tool = ProxyJson.object(value);
    if (!"function".equals(tool.get("type"))) { return value; }
    Kv parameters = ProxyJson.object(tool.get("parameters"));
    if (!"object".equals(parameters.get("type"))) { return value; }
    for (String union : List.of("oneOf", "anyOf")) {
      if (parameters.get(union) instanceof List<?> branches) {
        parameters.set(union, branches.stream().map(branch -> branch instanceof Map<?, ?> map && !map.containsKey("type")
            ? ProxyJson.object(branch).set("type", "object") : branch).toList());
      }
    }
    return tool.set("parameters", parameters);
  }

  // Go labels a plan/model mismatch as server_error. Preserve the original
  // message and type, but give clients that suppress free text a precise code.
  static byte[] modelError(byte[] body, String model) {
    Kv response;
    try { response = ProxyJson.parse(new String(body, StandardCharsets.UTF_8)); }
    catch (RuntimeException ignored) { return body; }
    return modelError(response, body, model);
  }

  static byte[] modelError(Kv response, byte[] body, String model) {
    Kv error = ProxyJson.object(response.get("error"));
    if ("server_error".equals(error.get("type")) && error.get("code") == null
        && error.get("message") instanceof String message && message.startsWith("Model " + model + " isn't included in OpenCode Go.")) {
      response.set("error", error.set("code", "model_not_found"));
      return JsonUtils.toJsonWithLongAsNumber(response).getBytes(StandardCharsets.UTF_8);
    }
    return body;
  }
}
