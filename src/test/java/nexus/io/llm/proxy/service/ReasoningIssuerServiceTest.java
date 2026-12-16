package nexus.io.llm.proxy.service;

import java.nio.charset.StandardCharsets;
import java.util.List;
import com.jfinal.kit.Kv;
import nexus.io.llm.proxy.model.Provider;
import nexus.io.tio.utils.json.JsonUtils;
import org.junit.Test;
import static org.junit.Assert.*;

/** Encrypted reasoning may only go back to the account and model that issued it. */
public class ReasoningIssuerServiceTest {
  private final ReasoningIssuerService service = new ReasoningIssuerService();

  private static Provider provider(String id, String apiKey) {
    Provider provider = new Provider();
    provider.id = id;
    provider.apiKey = apiKey;
    provider.metadata = Kv.create();
    return provider;
  }

  private void observe(String session, String issuer, String itemId) {
    Kv frame = Kv.create().set("type", "response.output_item.done")
        .set("item", Kv.create().set("id", itemId).set("type", "reasoning").set("summary", List.of()));
    service.observe(session, issuer, ("data: " + JsonUtils.toJsonWithLongAsNumber(frame) + "\n\n").getBytes(StandardCharsets.UTF_8));
  }

  private static Kv payload(String itemId) {
    return ProxyJson.parse("""
        {"input":[
          {"type":"reasoning","id":"%s","encrypted_content":"opaque","summary":[{"type":"summary_text","text":"think"}]},
          {"type":"message","role":"user","content":[{"type":"input_text","text":"hi"}]}
        ]}
        """.formatted(itemId));
  }

  private static boolean hasEncrypted(Kv payload) {
    return JsonUtils.toJsonWithLongAsNumber(payload).contains("opaque");
  }

  @Test public void directAndTranslatedFramesRecognizeMultilineReasoningAndRespectTheSizeLimit() {
    Provider account = provider("proxy-1", "sk-a");
    String issuer = service.issuer(account, "model");
    byte[] frame = ("event: done\r\ndata: {\"type\":\"response.output_item.done\",\r\n"
        + "data: \"item\":{\"id\":\"rs_multi\",\"type\":\"reasoning\"}}\r\n\r\n").getBytes(StandardCharsets.UTF_8);
    Kv event = new ProtocolFormatService().usageFrame(new nexus.io.llm.proxy.model.RequestRecord(), frame);
    service.observe("translated", issuer, frame);
    service.observeFrame("direct", issuer, frame.length, event);
    service.observeFrame("oversize", issuer, 8 * 1024 * 1024 + 1, event);
    for (String session : List.of("translated", "direct", "oversize")) {
      Kv request = payload("rs_multi");
      service.filter(request, "responses", session, account, "model");
      assertEquals(!"oversize".equals(session), hasEncrypted(request));
    }
  }

  @Test public void bufferedResponseKeepsTheByteLimitAndSessionBoundary() {
    Provider account = provider("proxy-1", "sk-a");
    String issuer = service.issuer(account, "model");
    String json = "{\"output\":[{\"type\":\"reasoning\",\"id\":\"rs_中\"}]}";
    service.observeBody("same", issuer, 8 * 1024 * 1024, json);
    service.observeBody("large", issuer, 8 * 1024 * 1024 + 1, json);
    service.observeBody("malformed", issuer, 1, "{");
    for (String session : List.of("same", "large", "malformed", "other")) {
      Kv request = payload("rs_中");
      service.filter(request, "responses", session, account, "model");
      assertEquals("same".equals(session), hasEncrypted(request));
    }
  }

  @Test public void bufferedObjectSharesTypedOutputAndNestedUsageOnlyForPlainResponses() {
    Provider account = provider("proxy-1", "sk-a");
    String issuer = service.issuer(account, "model");
    String json = "{\"output\":[{\"type\":\"reasoning\",\"id\":\"rs_ascii\",\"text\":\"a}b\"}],"
        + "\"model\":\"actual\",\"usage\":{\"input_tokens\":17,\"output_tokens_details\":{\"reasoning_tokens\":3}}}";
    byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
    Kv parsed = service.observeBuffered("same", issuer, bytes);
    var record = new nexus.io.llm.proxy.model.RequestRecord();
    new ProtocolFormatService().usageEvent(record, parsed);
    assertEquals("actual", record.responseModel);
    assertEquals(17, record.inputTokens);
    assertEquals(3, record.reasoningTokens);
    assertNull(service.observeBuffered(" ", issuer, bytes));
    assertNull(service.observeBuffered("other", issuer, new byte[8 * 1024 * 1024 + 1]));
    for (String fallback : List.of("data: " + json, "\ufeff" + json, json.substring(0, json.length() - 1),
        json.replace("actual", "中"), json.replace("actual", "\\u4e2d"), json.replace("actual", "$ref"), "{bad}")) {
      assertNull(service.observeBuffered("other", issuer, fallback.getBytes(StandardCharsets.UTF_8)));
    }
    for (String session : List.of("same", "other")) {
      Kv request = payload("rs_ascii");
      service.filter(request, "responses", session, account, "model");
      assertEquals("same".equals(session), hasEncrypted(request));
    }
  }

  @Test public void longBufferedStringsKeepQuotedPunctuationAndRejectSpecialBytesAtTheEnd() {
    String text = "a}/'b".repeat(32768);
    String prefix = "{\"metadata\":\"" + text;
    byte[] bytes = (prefix + "\",\"usage\":{\"input_tokens\":3}}").getBytes(StandardCharsets.UTF_8);
    assertEquals(text, service.observeBuffered("session", "issuer", bytes).getStr("metadata"));
    for (String tail : List.of("$ref\"}", "中\"}", "\\n\"}", "}", "\",/*x*/\"n\":1}")) {
      assertNull(service.observeBuffered("session", "issuer", (prefix + tail).getBytes(StandardCharsets.UTF_8)));
    }
  }

  @Test public void parsedEventsKeepReasoningOnlyForTheIssuingSession() {
    Provider account = provider("proxy-1", "sk-a");
    String issuer = service.issuer(account, "model");
    for (String type : List.of("response.output_item.done", "response.completed", "response.incomplete")) {
      Kv item = Kv.create().set("id", type).set("type", "reasoning");
      Kv event = Kv.create().set("type", type);
      if (type.equals("response.output_item.done")) event.set("item", item);
      else event.set("response", Kv.create().set("output", List.of(item)));
      service.observeEvent("session", issuer, event);
      Kv same = payload(type);
      service.filter(same, "responses", "session", account, "model");
      assertTrue(hasEncrypted(same));
      Kv foreign = payload(type);
      service.filter(foreign, "responses", "other", account, "model");
      assertFalse(hasEncrypted(foreign));
    }
  }

  @Test
  public void replaysOnlyToTheIssuingAccountAndModel() {
    Provider openai = provider("proxy-1", "sk-a");
    String issuer = service.issuer(openai, "gpt-6.2-sol");
    observe("session-a", issuer, "rs_1");

    Kv same = payload("rs_1");
    service.filter(same, "responses", "session-a", openai, "gpt-6.2-sol");
    assertTrue(hasEncrypted(same));
    assertEquals(2, ProxyJson.list(same.get("input")).size());

    Kv otherModel = payload("rs_1");
    service.filter(otherModel, "responses", "session-a", openai, "gpt-6.2-astra");
    assertFalse(hasEncrypted(otherModel));
    assertEquals(2, ProxyJson.list(otherModel.get("input")).size());

    Kv otherAccount = payload("rs_1");
    service.filter(otherAccount, "responses", "session-a", provider("proxy-1", "sk-b"), "gpt-6.2-sol");
    assertFalse(hasEncrypted(otherAccount));

    Kv otherSession = payload("rs_1");
    service.filter(otherSession, "responses", "session-b", openai, "gpt-6.2-sol");
    assertFalse(hasEncrypted(otherSession));
  }

  @Test
  public void unknownOrEmptyReasoningLeavesNoReplayableState() {
    Provider openai = provider("proxy-1", "sk-a");
    Kv unknown = payload("rs_missing");
    service.filter(unknown, "responses", "session-a", openai, "gpt-6.2-sol");
    assertFalse(hasEncrypted(unknown));

    Kv empty = ProxyJson.parse("""
        {"input":[{"type":"reasoning","id":"rs_empty","encrypted_content":"opaque","summary":[]},
                  {"type":"message","role":"user","content":[{"type":"input_text","text":"hi"}]}]}
        """);
    service.filter(empty, "responses", "session-a", openai, "gpt-6.2-sol");
    assertEquals(1, ProxyJson.list(empty.get("input")).size());
    assertEquals("message", ProxyJson.object(ProxyJson.list(empty.get("input")).get(0)).getStr("type"));
  }

  @Test
  public void providerPolicyOverridesTheAutomaticDecision() {
    Provider openai = provider("proxy-1", "sk-a");
    String issuer = service.issuer(openai, "gpt-6.2-sol");
    observe("session-a", issuer, "rs_1");

    openai.metadata.set("reasoning", "strip");
    Kv stripped = payload("rs_1");
    service.filter(stripped, "responses", "session-a", openai, "gpt-6.2-sol");
    assertFalse(hasEncrypted(stripped));

    openai.metadata.set("reasoning", "pass");
    Kv passed = payload("rs_1");
    service.filter(passed, "responses", "session-a", openai, "gpt-6.2-sol");
    assertTrue(hasEncrypted(passed));
  }

  @Test
  public void otherProtocolsAndMissingInputAreUntouched() {
    Provider openai = provider("proxy-1", "sk-a");
    Kv chat = ProxyJson.parse("""
        {"messages":[{"role":"user","content":[{"type":"text","text":"hi"}]}]}
        """);
    String before = JsonUtils.toJsonWithLongAsNumber(chat);
    service.filter(chat, "openai", "session-a", openai, "gpt-6.2-sol");
    assertEquals(before, JsonUtils.toJsonWithLongAsNumber(chat));
  }

  @Test
  public void identitiesSeparateAccountsAndModels() {
    Provider openai = provider("proxy-1", "sk-a");
    String base = service.issuer(openai, "gpt-6.2-sol");
    assertNotEquals(base, service.issuer(openai, "gpt-6.2-astra"));
    assertNotEquals(base, service.issuer(provider("proxy-1", "sk-b"), "gpt-6.2-sol"));
    assertNotEquals(base, service.issuer(provider("proxy-2", "sk-a"), "gpt-6.2-sol"));
    assertEquals(base, service.issuer(provider("proxy-1", "sk-a"), "gpt-6.2-sol"));
  }
}
