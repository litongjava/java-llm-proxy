package nexus.io.llm.proxy.service;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import com.jfinal.kit.Kv;
import nexus.io.tio.utils.json.JsonUtils;
import org.junit.Test;
import static org.junit.Assert.*;

public class OpenCodeUsageConversionTest {
  @Test
  public void preservesOnlyReportedBillingFieldsWhenRebuildingUsage() throws Exception {
    for (String from : List.of("openai", "responses")) {
      boolean chat = "openai".equals(from);
      Kv source = ProxyJson.parse(chat
          ? """
              {"choices":[{"message":{"role":"assistant","content":"ok"}}],"usage":{"prompt_tokens":10,"completion_tokens":3}}
              """
          : """
              {"output":[{"type":"message","role":"assistant","content":[{"type":"output_text","text":"ok"}]}],"usage":{"input_tokens":10,"output_tokens":3}}
              """);
      Kv tokens = ProxyJson.object(source.get("usage")).set("private_field", 42);
      for (String billing : List.of("{}", "{\"cost\":0.0123}", "{\"opencode\":{\"list_cost\":0}}", """
          {"cost":0,"opencode":{"billing_source":"subscription","list_cost":0.002,"allowance":{"remaining":0},"tokens":{"input":10,"output":3}}}
          """)) {
        Kv usage = Kv.create().set(tokens).set(ProxyJson.parse(billing));
        source.set("usage", usage);
        String events = chat
            ? "data: {\"choices\":[{\"finish_reason\":\"stop\"}]}\n\ndata: {\"choices\":[],\"usage\":" + JsonUtils.toJsonWithLongAsNumber(usage) + "}\n\ndata: [DONE]\n\n"
            : "data: {\"type\":\"response.completed\",\"response\":" + JsonUtils.toJsonWithLongAsNumber(source) + "}\n\n";
        for (String to : List.of(chat ? "responses" : "openai", "anthropic", "gemini")) {
          String key = "gemini".equals(to) ? "usageMetadata" : "usage";
          Kv converted = new ProtocolConversionService().response(source, from, to, "m");
          verify(usage, ProxyJson.object(converted.get(key)), to, false);
          try (ProtocolEventStream stream = new ProtocolEventStream(new ByteArrayInputStream(events.getBytes(StandardCharsets.UTF_8)), from, to, "m")) {
            Kv last = Kv.create();
            for (String line : new String(stream.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
              if (!line.startsWith("data: {")) { continue; }
              Kv event = ProxyJson.parse(line.substring(6));
              if (event.containsKey("response")) { event = ProxyJson.object(event.get("response")); }
              if (event.containsKey(key)) { last = ProxyJson.object(event.get(key)); }
            }
            verify(usage, last, to, "openai".equals(to));
          }
        }
      }
    }
  }

  private void verify(Kv source, Kv result, String to, boolean rawUsage) {
    for (String key : List.of("cost", "opencode")) {
      assertEquals(key, source.containsKey(key), result.containsKey(key));
      assertEquals(key, source.get(key), result.get(key));
    }
    assertEquals(rawUsage, result.containsKey("private_field"));
    assertEquals(10, ProxyJson.number(result, "gemini".equals(to) ? "promptTokenCount" : "openai".equals(to) ? "prompt_tokens" : "input_tokens", -1));
    assertEquals(3, ProxyJson.number(result, "gemini".equals(to) ? "candidatesTokenCount" : "openai".equals(to) ? "completion_tokens" : "output_tokens", -1));
  }
}
