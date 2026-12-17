package nexus.io.llm.proxy.service;

import static java.nio.charset.StandardCharsets.UTF_8;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.util.List;
import java.util.Map;
import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONFactory;
import com.alibaba.fastjson2.util.IOUtils;
import com.jfinal.kit.Kv;

/** Observer view only. Forward, capture and deliver to plugins using the original bytes. */
final class EventEnvelope {
  private static final int EDGE = 8192;
  private static final String PRESENT = "~";

  private EventEnvelope() { }

  static Kv read(byte[] data) {
    Object parsed = read(data, 0, data.length);
    if (!(parsed instanceof Kv event)) return ProxyJson.object(parsed);
    // WebSocket observers historically stringify keys in parser order, including numeric keys.
    for (Object key : event.keySet()) if (!(key instanceof String)) return ProxyJson.object(JSON.parse(data));
    return event;
  }

  static Object read(byte[] data, int offset, int length) {
    Object view = project(data, offset, length);
    if (view != null) return view;
    var context = JSONFactory.createReadContext();
    // Keep the untyped parser. Its supplier also applies to nested objects, which must stay JSONObjects.
    if (length > 1 && length <= EDGE && data[offset] == '{'
        && IOUtils.indexOfChar(data, '{', offset + 1, offset + length) < 0) {
      context.setObjectSupplier(Kv::create);
    }
    return JSON.parse(data, offset, length, UTF_8, context);
  }

  // Only one string may span the middle. Bound the copy even for very large events.
  private static Object project(byte[] data, int offset, int length) {
    int end = offset + length;
    if (length < 65536 || data[offset] != '{' || data[end - 1] != '}') return null;
    int start = offset + EDGE;
    while (start > offset + 1 && (data[start - 1] != '"' || data[start - 2] == '\\')) start--;
    int colon = start - 2;
    while (colon > offset && data[colon] <= ' ') colon--;
    if (colon <= offset || data[colon] != ':') return null;

    int close = IOUtils.isNonSlashASCII(data, offset, length)
        ? IOUtils.indexOfDoubleQuoteV(data, offset + EDGE, end) : stringEnd(data, start, end);
    if (close < end - EDGE) return null;
    byte[] small = new byte[start - offset + 1 + end - close];
    System.arraycopy(data, offset, small, 0, start - offset);
    System.arraycopy(data, close, small, start - offset + 1, end - close);
    // No existing marker, references, single-quoted strings or comments in the envelope.
    for (byte b : small) if (b < 0 || b == '\\' || b == '~' || b == '$' || b == '\'' || b == '/') return null;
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

  // Validate only the omitted string. On ambiguity let the original parser decide.
  private static int stringEnd(byte[] data, int start, int end) {
    boolean unicode = false;
    for (int i = start; i < end; i++) {
      byte b = data[i];
      if (b < 0) unicode = true;
      else if (b < ' ') return -1;
      else if (b == '"') {
        if (unicode) {
          var decoder = UTF_8.newDecoder();
          ByteBuffer input = ByteBuffer.wrap(data, start, i - start);
          CharBuffer scratch = CharBuffer.allocate(2048);
          var result = decoder.decode(input, scratch, true);
          while (result.isOverflow()) result = decoder.decode(input, scratch.clear(), true);
          if (result.isError()) return -1;
        }
        return i;
      } else if (b == '\\') {
        if (++i == end) return -1;
        if (data[i] == 'u') {
          for (int j = 0; j < 4; j++) if (++i == end || !IOUtils.isHex(data[i])) return -1;
        } else if ("\"\\/bfnrt".indexOf(data[i]) < 0) return -1;
      }
    }
    return -1;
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
