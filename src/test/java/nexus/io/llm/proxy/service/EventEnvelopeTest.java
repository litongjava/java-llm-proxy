package nexus.io.llm.proxy.service;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.*;
import com.alibaba.fastjson2.JSON;
import com.jfinal.kit.Kv;
import nexus.io.llm.proxy.model.RequestRecord;
import org.junit.Test;

public class EventEnvelopeTest {
  private static final String LARGE = "ab+/".repeat(32768);
  private final ProtocolFormatService format = new ProtocolFormatService();

  @Test public void slicedSseKeepsUsageAndIssuerWithoutMaterializingOutput() {
    String body = "{\"type\":\"response.completed\",\"response\":{\"id\":\"r1\",\"output\":["
        + "{\"type\":\"reasoning\",\"id\":\"rs1\",\"encrypted_content\":\"" + LARGE + "\"}],"
        + "\"model\":\"actual\",\"usage\":{\"input_tokens\":12,\"output_tokens\":21}}}";
    String frame = "event: result\r\ndata: " + body + "\r\n\r\n";
    byte[] bytes = ("abcdef\r\n" + frame + "\r\nmore").getBytes(UTF_8);
    var record = new RequestRecord();
    Kv event = format.usageFrame(record, bytes, 8, frame.length());
    assertEquals(12, record.inputTokens);
    assertEquals(21, record.outputTokens);
    assertEquals("actual", record.responseModel);
    Kv response = ProxyJson.object(event.get("response"));
    assertEquals("r1", response.getStr("id"));
    Kv item = ProxyJson.object(ProxyJson.list(response.get("output")).getFirst());
    assertEquals("rs1", item.getStr("id"));
    assertTrue(item.getStr("encrypted_content").length() < 32);
    assertEquals("abcdef\r\n" + frame + "\r\nmore", new String(bytes, UTF_8));
  }

  @Test public void websocketAndSsePreserveNonEmptyDeltasAndRawBytes() {
    String body = "{\"type\":\"response.output_text.delta\",\"delta\":\"" + LARGE + "\"}";
    byte[] wire = body.getBytes(UTF_8);
    Kv ws = ProxyJson.object(EventEnvelope.read(wire));
    Kv sse = format.usageFrame(new RequestRecord(), ("data: " + body + "\n\n").getBytes(UTF_8));
    assertEquals(ws, sse);
    assertTrue(StreamOutputService.hasOutput(sse));
    assertTrue(ws.getStr("delta").length() < 32);
    assertEquals(body, new String(wire, UTF_8));
  }

  @Test public void largeOutputFieldsAreNotNeededForObserverDecisions() {
    for (String field : new String[]{"\"metadata\":{\"notes\":\"%s\"}", "\"output\":[{\"result\":\"%s\"}]",
        "\"output\":[{\"content\":[{\"text\":\"%s\"}]}]", "\"output\":[{\"arguments\":\"%s\"}]"}) {
      String body = "{\"type\":\"response.completed\",\"response\":{" + field.formatted(LARGE) + ",\"id\":\"r\"}}";
      Kv event = ProxyJson.object(EventEnvelope.read(body.getBytes(UTF_8)));
      assertEquals("r", ProxyJson.object(event.get("response")).getStr("id"));
      assertTrue(JSON.toJSONString(event).length() < 256);
    }
  }

  @Test public void nonPayloadsErrorsEscapesAndAmbiguousInputsUseTheOriginalParser() {
    for (String body : new String[]{"{\"type\":\"error\",\"delta\":\"%s\",\"error\":{\"message\":\"bad\"}}",
        "{\"type\":\"response.failed\",\"response\":{\"metadata\":{\"x\":\"%s\"}}}",
        "{\"type\":\"response.completed\",\"response\":{\"id\":\"%s\",\"metadata\":{\"x\":\"~\"}}}",
        "{\"type\":\"response.completed\",\"response\":{\"model\":\"%s\"}}",
        "{\"type\":\"response.output_text.delta\",\"delta\":\"%s\",\"delta\":\"later\"}",
        "{\"type\":\"response.output_text.delta\",\"delta\":\"中🙂%s\"}",
        "{\"type\":\"response.output_text.delta\",\"delta\":\"%s\\n\"}",
        "{\"type\":\"response.output_text.delta\",\"delta\":\"%s\",\"alias\":{\"$ref\":\"$.delta\"}}",
        "{\"type\":\"response.output_text.delta\",\"delta\":\"%s\",\"other\":\"%s\"}"}) {
      byte[] wire = body.formatted(LARGE, LARGE).getBytes(UTF_8);
      assertEquals(JSON.parse(wire), EventEnvelope.read(wire));
    }
  }

  @Test public void malformedSuffixIsNotIgnored() {
    String broken = "{\"type\":\"response.output_text.delta\",\"delta\":\"" + LARGE + "\",\"usage\":]}";
    try { EventEnvelope.read(broken.getBytes(UTF_8)); fail(); } catch (com.alibaba.fastjson2.JSONException expected) { }
    assertTrue(format.usageFrame(new RequestRecord(), ("data: " + broken + "\n\n").getBytes(UTF_8)).isEmpty());
  }

  @Test public void observerViewHasBoundedEdgesAndNeverReplacesKeys() {
    String prefix = "{\"type\":\"response.output_text.delta\",\"delta\": \"";
    for (int size : new int[]{65535, 65536, 65537}) {
      String body = prefix + "x".repeat(size - prefix.length() - 2) + "\"}";
      Kv event = ProxyJson.object(EventEnvelope.read(body.getBytes(UTF_8)));
      assertEquals(size >= 65536, event.getStr("delta").length() < 32);
    }
    for (String body : new String[]{prefix + LARGE + "\",\"extra\":\"" + "x".repeat(8192) + "\"}",
        "{\"type\":\"response.completed\",\"" + LARGE + "\":\"key\"}",
        "{\"type\":\"response.completed\",\"response\":{\"id\":\"" + LARGE + "\"}}"}) {
      byte[] wire = body.getBytes(UTF_8);
      assertEquals(JSON.parse(wire), EventEnvelope.read(wire));
    }
  }
}
