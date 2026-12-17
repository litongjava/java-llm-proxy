package nexus.io.llm.proxy.service;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.*;
import com.alibaba.fastjson2.JSONException;
import com.alibaba.fastjson2.TypeReference;
import java.util.Map;
import nexus.io.tio.utils.json.JsonUtils;
import org.junit.Test;

public class ProxyJsonLargeInputTest {
  private static final String LONG = "🙂中\\n".repeat(120000);

  @Test public void chunksEndOnCompleteCodePointsAndEscapes() {
    for (String boundary : new String[]{"🙂", "中", "é", "\\\\", "\\\"", "\\n", "\\uD83D\\uDE42", "\\u0000"}) {
      String raw = "{\"model\":\"中文\",\"input\" : \"" + "a".repeat(65535) + boundary + LONG
          + "\" \r\n, \"metadata\":{\"large\":9007199254740993,\"values\":[true,1.5,null]}}";
      assertEquals(ProxyJson.parse(raw), ProxyJson.parseBytes(raw.getBytes(UTF_8)));
    }
  }

  @Test public void preservesLastFieldAndDoesNotReplaceDuplicateOrNestedInputs() {
    for (String raw : new String[]{"{\"input\":\"" + LONG + "\"  }", "{\"input\":\"" + LONG + "\",\"input\":42}",
        "{\"response\":{\"input\":\"" + LONG + "\"}}", "{\"input\":\"" + LONG + "\",\"copy\":{\"$ref\":\"$.input\"}}",
        "{\"input\":\"" + LONG + "\",\"\\u0069nput\":false}", "{\"input\":\"" + LONG + "\",\"copy\":{\"\\u0024ref\":\"\\u0024.input\"}}"}) {
      assertEquals(ProxyJson.parse(raw), ProxyJson.parseBytes(raw.getBytes(UTF_8)));
    }
  }

  @Test public void malformedTailMatchesTheTypedReader() {
    for (String tail : new String[]{"\"} true", "\\uZZZZ\"}", "\",\"a\":]}", "\"", "\" , , }", "\\u12\"}", "\"中}"}) {
      byte[] raw = ("{\"input\":\"" + LONG + tail).getBytes(UTF_8);
      Map<String, Object> expected;
      try {
        expected = JsonUtils.parse(raw, new TypeReference<Map<String, Object>>() {}.getType());
      } catch (JSONException rejected) {
        try {
          ProxyJson.parseBytes(raw);
          fail("accepted malformed tail: " + tail);
        } catch (JSONException expectedFailure) { }
        continue;
      }
      assertEquals(tail, expected, ProxyJson.parseBytes(raw));
    }
  }
}
