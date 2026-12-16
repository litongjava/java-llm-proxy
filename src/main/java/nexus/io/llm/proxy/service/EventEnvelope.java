package nexus.io.llm.proxy.service;

import static java.nio.charset.StandardCharsets.UTF_8;
import java.util.List;
import java.util.Map;
import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONFactory;
import com.alibaba.fastjson2.util.IOUtils;

/** Observer view only. Forward, capture and deliver to plugins using the original bytes. */
final class EventEnvelope {
  private static final int EDGE = 8192;
  private static final String PRESENT = "~";

  private EventEnvelope() { }

  static Object read(byte[] data) {
    Object view = project(data, 0, data.length);
    return view != null ? view : JSON.parse(data);
  }

  static Object read(byte[] data, int offset, int length) {
    Object view = project(data, offset, length);
    return view != null ? view : JSON.parse(data, offset, length, UTF_8, JSONFactory.createReadContext());
  }

  // Only one unescaped string may span the middle. Bound the copy even for very large events.
  private static Object project(byte[] data, int offset, int length) {
    int end = offset + length;
    if (length < 65536 || data[offset] != '{' || data[end - 1] != '}') return null;
    int close = IOUtils.indexOfDoubleQuoteV(data, offset + EDGE, end);
    if (close < end - EDGE || !IOUtils.isNonSlashASCII(data, offset, length)) return null;
    int start = offset + EDGE;
    while (start > offset && data[start - 1] != '"') start--;
    int colon = start - 2;
    while (colon > offset && data[colon] <= ' ') colon--;
    if (colon <= offset || data[colon] != ':') return null;

    byte[] small = new byte[start - offset + 1 + end - close];
    System.arraycopy(data, offset, small, 0, start - offset);
    System.arraycopy(data, close, small, start - offset + 1, end - close);
    // No existing marker, references, single-quoted strings or comments in the envelope.
    for (byte b : small) if (b == '~' || b == '$' || b == '\'' || b == '/') return null;
    small[start - offset] = '~';
    Object parsed;
    try { parsed = JSON.parse(small); }
    catch (RuntimeException invalid) { return null; }
    if (!(parsed instanceof Map<?, ?> event) || !(event.get("type") instanceof String type)
        || !type.startsWith("response.") || type.equals("response.failed")) return null;
    // Never substitute a model, id, error or usage value. A delta only needs its non-empty flag.
    if (PRESENT.equals(event.get("delta")) || output(event.get("item"))) return event;
    if (event.get("response") instanceof Map<?, ?> response) {
      if (response.get("metadata") instanceof Map<?, ?> metadata && metadata.containsValue(PRESENT)) return event;
      if (response.get("output") instanceof List<?> items) {
        for (Object item : items) if (output(item)) return event;
      }
    }
    return null;
  }

  private static boolean output(Object value) {
    if (!(value instanceof Map<?, ?> item)) return false;
    if (PRESENT.equals(item.get("encrypted_content")) || PRESENT.equals(item.get("result"))
        || PRESENT.equals(item.get("arguments"))) return true;
    if (item.get("content") instanceof List<?> parts) {
      for (Object part : parts) {
        if (part instanceof Map<?, ?> content && PRESENT.equals(content.get("text"))) return true;
      }
    }
    return false;
  }
}
