package nexus.io.llm.proxy.service;

import java.util.List;
import com.alibaba.fastjson2.JSON;
import com.jfinal.kit.Kv;
import nexus.io.model.exception.BusinessException;
import org.junit.Test;
import static org.junit.Assert.*;

public class MediaConversionTest {
  private final ProtocolConversionService converter = new ProtocolConversionService();

  @Test public void preservesAudioAndPdfAcrossChatAndResponsesHistory() {
    Kv chat = ProxyJson.parse("""
        {"messages":[{"role":"user","content":[
          {"type":"input_audio","input_audio":{"format":"mp3","data":"+/8="}},
          {"type":"file","file":{"filename":"doc.pdf","file_data":"data:application/pdf;base64,AAE="}}]},
          {"role":"tool","tool_call_id":"read","content":[{"type":"input_audio","input_audio":{"format":"wav","data":"YWJj"}}]},
          {"role":"user","content":"describe"}]}
        """);
    String original = JSON.toJSONString(chat);
    for (boolean stream : List.of(true, false)) {
      Kv responses = converter.request(chat, "openai", "responses", "model", stream);
      List<?> items = ProxyJson.list(responses.get("input"));
      List<?> content = ProxyJson.list(ProxyJson.object(items.getFirst()).get("content"));
      assertEquals("data:audio/mpeg;base64,+/8=", ProxyJson.object(content.getFirst()).get("audio_url"));
      assertEquals("doc.pdf", ProxyJson.object(content.getLast()).get("filename"));
      assertEquals("data:audio/wav;base64,YWJj", ProxyJson.object(ProxyJson.list(ProxyJson.object(items.get(1)).get("output")).getFirst()).get("audio_url"));
      List<?> back = ProxyJson.list(converter.request(responses, "responses", "openai", "model", stream).get("messages"));
      assertEquals(ProxyJson.list(chat.get("messages")).subList(0, 2), back.subList(0, 2));
      assertEquals(original, JSON.toJSONString(chat));
    }
  }

  @Test public void separatesGeminiToolMediaFromTextAndRetainsMimeAndBytes() {
    Kv gemini = ProxyJson.parse("""
        {"contents":[{"role":"model","parts":[{"functionCall":{"name":"read","id":"c","args":{}}}]},
          {"role":"user","parts":[{"functionResponse":{"name":"read","id":"c","response":{"ok":true},"parts":[
            {"inline_data":{"mime_type":"application/pdf","data":"AAE="}},
            {"inlineData":{"mimeType":"audio/wav","data":"AQI="}},
            {"inlineData":{"mimeType":"video/webm","data":"+/8="}}]}}]}]}
        """);
    Kv responses = converter.request(gemini, "gemini", "responses", "model", false);
    List<?> output = ProxyJson.list(ProxyJson.object(ProxyJson.list(responses.get("input")).getLast()).get("output"));
    assertEquals(4, output.size());
    assertEquals("data:video/webm;base64,+/8=", ProxyJson.object(output.getLast()).get("file_data"));
    Kv back = converter.request(responses, "responses", "gemini", "model", true);
    Kv last = ProxyJson.object(ProxyJson.list(back.get("contents")).getLast());
    Kv function = ProxyJson.object(ProxyJson.object(ProxyJson.list(last.get("parts")).getFirst()).get("functionResponse"));
    assertEquals(3, ProxyJson.list(function.get("parts")).size());
    assertFalse(JSON.toJSONString(function.get("response")).contains("+/8="));
    assertEquals("AQI=", ProxyJson.object(ProxyJson.object(ProxyJson.list(function.get("parts")).get(1)).get("inlineData")).get("data"));
  }

  @Test public void keepsReferencesNativeAndRejectsLossyConversions() {
    for (String part : List.of("{\"type\":\"input_file\",\"file_id\":\"file-x\"}",
        "{\"type\":\"input_video_reference\",\"video_id\":\"one\"}",
        "{\"type\":\"input_audio\",\"audio_url\":\"data:audio/wav;base64,AA==\"}")) {
      Kv body = ProxyJson.parse("{\"input\":[{\"role\":\"user\",\"content\":[" + part + "]}]}");
      assertSame(body, converter.request(body, "responses", "responses", "model", true));
      try { converter.request(body, "responses", "anthropic", "model", true); fail("Expected an explicit conversion error"); }
      catch (BusinessException expected) { assertEquals(400, expected.getStatus()); }
    }
  }

  @Test public void payloadRulesAndCodexNormalizationPreserveUntargetedMedia() {
    Kv body = ProxyJson.parse("""
        {"input":[{"role":"user","content":[{"type":"input_audio","audio_url":"data:audio/wav;base64,+/8="}]},
          {"type":"function_call_output","output":[{"type":"input_file","file_data":"data:application/pdf;base64,AA=="}]}]}
        """);
    String original = JSON.toJSONString(body.get("input"));
    Kv rules = ProxyJson.parse("""
        {"override":[{"models":[{"protocol":"codex","exist":["input.0.content.0.audio_url"]}],"params":{"reasoning.effort":"low"}}]}
        """);
    new PayloadRuleService().applyRules(body, rules, "model", "responses", "responses", Kv.create());
    assertEquals("low", ProxyJson.object(body.get("reasoning")).get("effort"));
    var provider = new nexus.io.llm.proxy.model.Provider();
    provider.authType = "oauth";
    provider.upstreamType = "codex";
    Kv sent = new OAuthTransportService().payload(provider, body, "gpt-6.3-astra", "/responses");
    assertEquals(original, JSON.toJSONString(sent.get("input")));
  }
}
