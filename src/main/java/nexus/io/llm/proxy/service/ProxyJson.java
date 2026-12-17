package nexus.io.llm.proxy.service;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONException;
import com.alibaba.fastjson2.JSONReader;
import com.alibaba.fastjson2.TypeReference;
import com.alibaba.fastjson2.util.IOUtils;
import com.jfinal.kit.Kv;
import nexus.io.tio.utils.json.FastJson2;
import nexus.io.tio.utils.json.Json;
import nexus.io.tio.utils.json.JsonUtils;
import nexus.io.tio.utils.json.MixedJson;

public final class ProxyJson {
  private static final java.lang.reflect.Type MAP_TYPE = new TypeReference<Map<String, Object>>() {}.getType();

  private ProxyJson() { }

  public static Kv object(Object value) {
    Kv result = Kv.create();
    if (value instanceof Map<?, ?> values) {
      values.forEach((key, item) -> result.set(String.valueOf(key), item));
    }
    return result;
  }

  public static Kv parse(String value) {
    return object(JsonUtils.parseToMap(value, String.class, Object.class));
  }

  static Kv parseBytes(byte[] value) {
    if (value.length >= 1024 * 1024 && fastJsonReader() && !IOUtils.isNonSlashASCII(value, 0, value.length)) {
      Kv request = largeInput(value);
      if (request != null) return request;
    }
    return object(JsonUtils.parse(value, MAP_TYPE));
  }

  static boolean fastJsonReader() {
    Class<?> parser = Json.getJson().getClass();
    return parser == MixedJson.class || parser == FastJson2.class;
  }

  // Fastjson2 2.0.66 caches the scratch char[] of an escaped or non-ASCII string per cache slot.
  // Only split a dominant, unambiguous top-level input. Let the typed reader handle everything else.
  private static Kv largeInput(byte[] body) {
    int start = -1, end = -1;
    try (var reader = JSONReader.of(body)) {
      if (!reader.nextIfObjectStart()) return null;
      while (!reader.nextIfObjectEnd()) {
        if (reader.current() != '"') return null;
        if (!"input".equals(reader.readFieldName())) {
          reader.skipValue();
          continue;
        }
        if (start >= 0 || reader.current() != '"') return null;
        start = reader.getOffset();
        reader.skipValue();
        end = reader.getOffset() - 2;
        // skipValue consumes the optional comma and whitespace before the next token.
        boolean comma = false;
        while (end >= start && body[end] != '"') {
          byte b = body[end--];
          if (b == ',' && !comma) comma = true;
          else if (b != ' ' && b != '\t' && b != '\r' && b != '\n') return null;
        }
        if (end - start < body.length / 2 || body[start - 1] != '"') return null;
      }
    } catch (JSONException invalid) {
      return null;
    }
    if (start < 0 || IOUtils.isNonSlashASCII(body, start, end - start)) return null;
    byte[] envelope = new byte[body.length - (end - start)];
    System.arraycopy(body, 0, envelope, 0, start);
    System.arraycopy(body, end, envelope, start, body.length - end);
    // References (including escaped keys) must resolve against the original, not the placeholder.
    if (IOUtils.indexOfChar(envelope, '$', 0, envelope.length) >= 0
        || IOUtils.indexOfChar(envelope, '\\', 0, envelope.length) >= 0) return null;
    Kv request = object(JsonUtils.parse(envelope, MAP_TYPE));
    if (!"".equals(request.get("input"))) return null;
    return request.set("input", decodeText(body, start, end));
  }

  private static String decodeText(byte[] body, int start, int end) {
    var parts = new ArrayList<String>();
    // Allow a final six-byte escape and both quotes. Never split a UTF-8 code point.
    byte[] block = new byte[65536 + 8];
    block[0] = '"';
    while (start < end) {
      int next = start;
      while (next < end && next - start < 65536) {
        if (body[next++] == '\\' && next < end) {
          byte escape = body[next++];
          if (escape == 'u') next += 4;
          else if (escape == 'x') next += 2;
        }
      }
      while (next < end && (body[next] & 0xc0) == 0x80) next++;
      if (next > end) throw new JSONException("Invalid input escape");
      int length = next - start;
      System.arraycopy(body, start, block, 1, length);
      block[length + 1] = '"';
      parts.add(JSON.parseObject(block, 0, length + 2, StandardCharsets.UTF_8, String.class));
      start = next;
    }
    return String.join("", parts);
  }

  public static String text(Kv value, String key, String fallback) {
    Object raw = value.get(key);
    return raw == null || raw.toString().isBlank() ? fallback : raw.toString();
  }

  public static long number(Kv value, String key, long fallback) {
    Object raw = value.get(key);
    try {
      return raw == null ? fallback : Long.parseLong(raw.toString());
    } catch (NumberFormatException error) {
      return fallback;
    }
  }

  public static List<?> list(Object value) {
    return value instanceof List<?> values ? values : List.of();
  }
}
