package nexus.io.llm.proxy.service;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.*;
import java.util.Arrays;
import java.util.stream.Collectors;
import com.alibaba.fastjson2.JSON;
import nexus.io.llm.proxy.model.RequestRecord;
import nexus.io.tio.utils.environment.EnvUtils;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class StreamMergerTest {
  @Rule public TemporaryFolder folder = new TemporaryFolder();

  private static String stream(String... events) {
    return Arrays.stream(events).map(event -> "data: " + event + "\n\n").collect(Collectors.joining());
  }

  private static void check(String expected, String... events) {
    assertEquals(JSON.parse(expected), JSON.parse(StreamMerger.merge(stream(events))));
  }

  private static final String[] RESPONSES = {
      "{\"type\":\"codex.rate_limits\",\"plan_type\":\"pro\"}",
      "{\"type\":\"response.created\",\"response\":{\"id\":\"r\",\"tools\":[\"big\"]}}",
      "{\"type\":\"response.output_text.delta\",\"delta\":\"x\"}",
      "{\"type\":\"response.output_item.done\",\"output_index\":1,\"item\":{\"id\":\"b\"}}",
      "{\"type\":\"response.output_item.done\",\"output_index\":0,\"item\":{\"id\":\"a\"}}",
      "{\"type\":\"response.completed\",\"response\":{\"id\":\"r\",\"output\":[],\"error\":null}}" };

  @Test public void responsesUseTheFinalEventOrItsFinishedItems() {
    String whole = "{\"id\":\"r\",\"output\":[{\"id\":\"a\"},{\"id\":\"b\"}],\"error\":null,"
        + "\"other_events\":[{\"type\":\"codex.rate_limits\",\"plan_type\":\"pro\"}]}";
    check(whole, RESPONSES);
    assertNull(StreamMerger.merge(stream(Arrays.copyOf(RESPONSES, 5))));
    assertNull(StreamMerger.merge(stream(RESPONSES) + stream("{\"type\":\"response.failed\"}")));
  }

  private static final String[] CHAT = {
      "{\"id\":\"c\",\"object\":\"chat.completion.chunk\",\"created\":1,\"choices\":[{\"index\":0,\"finish_reason\":null,\"delta\":{\"role\":\"assistant\",\"reasoning_content\":\"想\"}}]}",
      "{\"id\":\"c\",\"created\":2,\"choices\":[{\"index\":0,\"delta\":{\"reasoning_content\":\"一想\",\"content\":null}}]}",
      "{\"choices\":[{\"index\":0,\"delta\":{\"content\":\"a\"}}]}",
      "{\"choices\":[{\"index\":0,\"delta\":{\"content\":\"b\",\"tool_calls\":[{\"index\":0,\"id\":\"t\",\"function\":{\"name\":\"Read\",\"arguments\":\"\"}},{\"index\":1,\"id\":\"u\",\"function\":{\"name\":\"Bash\",\"arguments\":\"{\\\"x\\\"\"}}]}}]}",
      "{\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"{}\"}},{\"index\":1,\"function\":{\"arguments\":\":1}\"}}]}}]}",
      "{\"choices\":[{\"index\":0,\"finish_reason\":\"tool_calls\",\"delta\":{}}]}",
      "{\"choices\":[],\"usage\":{\"prompt_tokens\":5}}",
      "[DONE]" };

  @Test public void chatJoinsTextReasoningAndInterleavedToolCalls() {
    check("{\"id\":\"c\",\"object\":\"chat.completion\",\"created\":1,\"usage\":{\"prompt_tokens\":5},\"choices\":[{\"index\":0,\"finish_reason\":\"tool_calls\","
        + "\"message\":{\"role\":\"assistant\",\"reasoning_content\":\"想一想\",\"content\":\"ab\",\"tool_calls\":["
        + "{\"index\":0,\"id\":\"t\",\"function\":{\"name\":\"Read\",\"arguments\":\"{}\"}},"
        + "{\"index\":1,\"id\":\"u\",\"function\":{\"name\":\"Bash\",\"arguments\":\"{\\\"x\\\":1}\"}}]}}]}", CHAT);
    assertNull("interrupted", StreamMerger.merge(stream(Arrays.copyOf(CHAT, 5))));
    assertNull(StreamMerger.merge(stream(CHAT) + stream("{\"error\":{\"message\":\"x\"}}")));
    // A field that could be a part or a replacement keeps the stream.
    assertNull(StreamMerger.merge(stream("{\"choices\":[{\"delta\":{\"mystery\":\"a\"}}]}",
        "{\"choices\":[{\"delta\":{\"mystery\":\"b\"},\"finish_reason\":\"stop\"}]}")));
  }

  @Test public void anthropicRebuildsBlocksSignaturesAndToolInput() {
    String[] events = {
        "{\"type\":\"message_start\",\"message\":{\"id\":\"m\",\"content\":[],\"stop_reason\":null,\"usage\":{\"input_tokens\":9,\"output_tokens\":1}}}",
        "{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"thinking\",\"thinking\":\"\",\"signature\":\"\"}}",
        "{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"thinking_delta\",\"thinking\":\"hm\"}}",
        "{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"signature_delta\",\"signature\":\"sig==\"}}",
        "{\"type\":\"content_block_stop\",\"index\":0}", "{\"type\":\"ping\"}",
        "{\"type\":\"content_block_start\",\"index\":1,\"content_block\":{\"type\":\"tool_use\",\"id\":\"t\",\"input\":{}}}",
        "{\"type\":\"content_block_delta\",\"index\":1,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"{\\\"p\\\":\"}}",
        "{\"type\":\"content_block_delta\",\"index\":1,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"1.50}\"}}",
        "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"tool_use\"},\"usage\":{\"output_tokens\":7}}",
        "{\"type\":\"message_stop\"}" };
    check("{\"id\":\"m\",\"stop_reason\":\"tool_use\",\"usage\":{\"input_tokens\":9,\"output_tokens\":7},\"content\":["
        + "{\"type\":\"thinking\",\"thinking\":\"hm\",\"signature\":\"sig==\"},{\"type\":\"tool_use\",\"id\":\"t\",\"input\":{\"p\":1.50}}]}", events);
    assertNull(StreamMerger.merge(stream(Arrays.copyOf(events, 10))));
    assertNull(StreamMerger.merge(stream(events) + stream("{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"new_delta\"}}")));
  }

  @Test public void geminiJoinsTextAndKeepsSignedPartsApart() {
    String[] events = {
        "{\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":[{\"text\":\"t1\",\"thought\":true}]}}]}",
        "{\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":[{\"text\":\"t2\",\"thought\":true},{\"text\":\"a\"}]}}]}",
        "{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"b\"},{\"functionCall\":{\"name\":\"f\"},\"thoughtSignature\":\"s\"}]}}]}",
        "{\"candidates\":[{\"finishReason\":\"STOP\"}],\"usageMetadata\":{\"totalTokenCount\":8}}" };
    String whole = "{\"usageMetadata\":{\"totalTokenCount\":8},\"candidates\":[{\"finishReason\":\"STOP\",\"content\":{\"role\":\"model\",\"parts\":["
        + "{\"text\":\"t1t2\",\"thought\":true},{\"text\":\"ab\"},{\"functionCall\":{\"name\":\"f\"},\"thoughtSignature\":\"s\"}]}}]}";
    check(whole, events);
    check(whole, Arrays.stream(events).map(event -> "{\"response\":" + event + "}").toArray(String[]::new));
  }

  @Test public void framingIsReadLikeAClientDoesAndAnythingElseIsKept() {
    String text = ": hi\r\nevent: x\r\ndata: {\"choices\":[{\"finish_reason\":\"stop\",\r\ndata:\"delta\":{\"content\":\"a\"}}]}\r\n\r\ndata: [DONE]\r\n\r\n";
    assertTrue(StreamMerger.merge(text).contains("\"content\":\"a\""));
    for (String kept : new String[] {"", "data: [DONE]\n\n", "{\"choices\":[]}", "data: {\"choices\":[\n\n",
        "data: {\"type\":\"unknown\"}\n\n", text.substring(0, text.length() - 20) + "\r\nodd line\r\n\r\n"}) {
      assertNull(kept, StreamMerger.merge(kept));
    }
  }

  @Test public void storedBodiesAreMergedWhateverHeldTheStream() throws Exception {
    String previous = EnvUtils.get("proxy.data-dir");
    EnvUtils.set("proxy.data-dir", folder.getRoot().toString());
    var storage = new StorageService();
    try {
      String padding = "{\"choices\":[{\"index\":0,\"delta\":{\"content\":\"" + "中x".repeat(1000) + "\"}}]}";
      String[] large = java.util.stream.Stream.concat(java.util.Collections.nCopies(60, padding).stream(), Arrays.stream(CHAT)).toArray(String[]::new);
      // A short body is a string, a larger one a buffer, and the largest a file.
      for (int limit : new int[] {BodyCapture.INLINE, 4096}) {
        for (String text : new String[] {stream(CHAT), stream(large)}) {
          for (boolean shared : new boolean[] {true, false}) {
            for (boolean complete : new boolean[] {true, false}) {
              RequestRecord record = new RequestRecord();
              record.id = limit + "-" + text.length() + shared + complete;
              record.stream = true;
              record.path = "/v1/chat/completions";
              record.status = 200;
              if (!complete) record.error = "Downstream disconnected";
              if (shared) capture(limit, text, record, "responseBody", "upstreamResponseBody");
              else {
                capture(limit, text, record, "responseBody");
                capture(limit, stream(RESPONSES), record, "upstreamResponseBody");
              }
              storage.record(record);
              BodyCapture.release(record);
              RequestRecord saved = storage.detail(record.id);
              assertEquals(record.id, complete ? StreamMerger.merge(text) : text, saved.responseBody);
              String upstream = shared ? text : stream(RESPONSES);
              assertEquals(record.id, complete ? StreamMerger.merge(upstream) : upstream, saved.upstreamResponseBody);
              var formatted = new ProtocolFormatService().format(saved);
              assertTrue(formatted.getResponse(), formatted.getResponse().contains("想") && formatted.getResponse().contains("Read"));
            }
          }
        }
      }
    } finally {
      storage.close();
      EnvUtils.set("proxy.data-dir", previous);
    }
  }

  private static void capture(int limit, String text, RequestRecord record, String... fields) {
    try (var capture = new BodyCapture(limit)) {
      capture.write(text.getBytes(UTF_8));
      capture.finish(record, fields);
    }
  }
}
