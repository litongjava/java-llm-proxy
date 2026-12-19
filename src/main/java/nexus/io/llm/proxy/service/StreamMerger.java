package nexus.io.llm.proxy.service;

import static java.nio.charset.StandardCharsets.UTF_8;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.alibaba.fastjson2.JSONWriter;
import nexus.io.llm.proxy.model.RequestRecord;
import nexus.io.tio.utils.environment.EnvUtils;
import nexus.io.tio.utils.hutool.FastByteArrayOutputStream;

/**
 * Stores a completed event stream as the one JSON response it stands for. Delivery is over by now.
 * Anything unfamiliar returns null and keeps the stream: a record must not lose what we cannot read.
 */
final class StreamMerger {
  private static final int MAX_BYTES = 16 * 1024 * 1024;

  private StreamMerger() { }

  /** Replaces the response bodies of {@code record}. Interrupted and failed streams stay as they are. */
  static void apply(RequestRecord record) {
    if (!record.stream || record.status < 200 || record.status >= 300 || record.error != null || record.responseTruncated
        || EnvUtils.getBoolean("proxy.store.keep-stream", false)) return;
    Object delivered = source(record, "responseBody", record.responseBody);
    Object upstream = source(record, "upstreamResponseBody", record.upstreamResponseBody);
    String merged = mergeSource(delivered);
    boolean same = delivered != null && (delivered == upstream || delivered.equals(upstream)
        || delivered instanceof FastByteArrayOutputStream bytes
            && upstream instanceof FastByteArrayOutputStream other && bytes.contentEquals(other));
    replace(record, "responseBody", merged);
    replace(record, "upstreamResponseBody", same ? merged : mergeSource(upstream));
  }

  private static Object source(RequestRecord record, String field, String text) {
    Object file = record.captures().get(field);
    if (file != null) return file;
    Object bytes = record.bufferedResponses().get(field);
    return bytes != null ? bytes : text;
  }

  private static String mergeSource(Object source) {
    try {
      if (source instanceof String text) return merge(text);
      if (source instanceof FastByteArrayOutputStream bytes) {
        return bytes.size() > MAX_BYTES ? null : merge(bytes.toString(UTF_8));
      }
      if (source instanceof FileChannel file && file.size() <= MAX_BYTES) {
        ByteBuffer bytes = ByteBuffer.allocate((int) file.size());
        while (bytes.hasRemaining() && file.read(bytes, bytes.position()) > 0) { }
        return bytes.hasRemaining() ? null : merge(new String(bytes.array(), UTF_8));
      }
    } catch (IOException | RuntimeException ignored) {
      // Keep the stream.
    }
    return null;
  }

  private static void replace(RequestRecord record, String field, String merged) {
    if (merged != null) record.replaceResponse(field, merged);
  }

  static String merge(String stream) {
    List<JSONObject> events;
    try { events = events(stream); }
    catch (RuntimeException invalid) { return null; }
    if (events == null) return null;
    JSONObject response = null;
    for (JSONObject event : events) {
      if (type(event).startsWith("response.")) response = responses(events);
      else if (type(event).equals("message_start")) response = anthropic(events);
      else if (event.get("choices") instanceof JSONArray) response = chat(events);
      else if (geminiBody(event).get("candidates") instanceof JSONArray) response = gemini(events);
      else continue;
      break;
    }
    return response == null ? null : JSON.toJSONString(response, JSONWriter.Feature.WriteMapNullValue);
  }

  private static String type(JSONObject event) {
    return event.get("type") instanceof String type ? type : "";
  }

  private static List<JSONObject> events(String stream) {
    List<JSONObject> events = new ArrayList<>();
    StringBuilder joined = null;
    String data = null;
    int length = stream.length();
    for (int start = 0; start <= length;) {
      int end = stream.indexOf('\n', start);
      if (end < 0) end = length;
      int stop = end > start && stream.charAt(end - 1) == '\r' ? end - 1 : end;
      if (stop == start) {
        if (joined != null) data = joined.toString();
        if (data != null && !data.isBlank() && !data.strip().equals("[DONE]")) {
          if (!(JSON.parse(data) instanceof JSONObject event)) return null;
          events.add(event);
        }
        data = null;
        joined = null;
      } else if (stream.startsWith("data:", start)) {
        int from = start + 5;
        if (from < stop && stream.charAt(from) == ' ') from++;
        String part = stream.substring(from, stop);
        if (data == null) data = part;
        else {
          if (joined == null) joined = new StringBuilder(data);
          joined.append('\n').append(part);
        }
      } else if (!stream.startsWith("event:", start) && !stream.startsWith("id:", start)
          && !stream.startsWith("retry:", start) && stream.charAt(start) != ':') {
        return null;
      }
      start = end + 1;
    }
    // Without a final blank line the last event is unfinished.
    return data == null ? events : null;
  }

  /** The last event holds the whole response. Some servers leave its output empty, but send each finished item. */
  private static JSONObject responses(List<JSONObject> events) {
    TreeMap<Integer, Object> items = new TreeMap<>();
    JSONObject response = null;
    JSONArray others = new JSONArray();
    for (JSONObject event : events) {
      String type = type(event);
      switch (type) {
        case "response.completed" -> {
          if (response != null || !(event.get("response") instanceof JSONObject body)) return null;
          response = body;
        }
        case "response.failed", "response.incomplete", "error" -> { return null; }
        case "response.output_item.done" -> {
          if (!(event.get("output_index") instanceof Number index)) return null;
          items.put(index.intValue(), event.get("item"));
        }
        default -> { if (!type.startsWith("response.")) others.add(event); }
      }
    }
    if (response == null) return null;
    if (!items.isEmpty() && (!(response.get("output") instanceof JSONArray output) || output.isEmpty())) {
      response.put("output", new JSONArray(items.values()));
    }
    // Such as the rate limits that arrive beside a WebSocket response.
    if (!others.isEmpty()) response.put("other_events", others);
    return response;
  }

  private static JSONObject chat(List<JSONObject> events) {
    JSONObject whole = new JSONObject();
    TreeMap<Integer, JSONObject> choices = new TreeMap<>();
    boolean finished = false;
    for (JSONObject event : events) {
      for (var entry : event.entrySet()) {
        String key = entry.getKey();
        Object value = entry.getValue();
        if (key.equals("error") && value != null) return null;
        if (key.equals("choices") && value instanceof JSONArray list) {
          for (Object item : list) {
            if (!(item instanceof JSONObject choice)) return null;
            int index = choice.getIntValue("index");
            if (!chatChoice(choices.computeIfAbsent(index, i -> new JSONObject()), choice)) return null;
            finished |= choice.get("finish_reason") != null;
          }
        } else if (value == null || key.equals("id") || key.equals("created") || key.equals("model")) {
          if (whole.get(key) == null) whole.put(key, value);
        } else {
          whole.put(key, value);
        }
      }
    }
    if (!finished) return null;
    whole.put("object", "chat.completion");
    choices.forEach((index, choice) -> choice.put("index", index));
    whole.put("choices", new JSONArray(choices.values()));
    return whole;
  }

  private static boolean chatChoice(JSONObject whole, JSONObject choice) {
    for (var entry : choice.entrySet()) {
      String key = entry.getKey();
      Object value = entry.getValue();
      if (key.equals("delta") && value instanceof JSONObject delta) {
        JSONObject message = child(whole, "message");
        for (var field : delta.entrySet()) if (!chatDelta(message, field.getKey(), field.getValue())) return false;
      } else if (key.equals("logprobs") && value instanceof JSONObject logprobs) {
        JSONObject known = child(whole, key);
        for (var field : logprobs.entrySet()) if (!add(known, field.getKey(), field.getValue())) return false;
      } else if (value != null || !whole.containsKey(key)) {
        whole.put(key, value);
      }
    }
    return true;
  }

  private static JSONObject child(JSONObject parent, String key) {
    if (parent.get(key) instanceof JSONObject known) return known;
    JSONObject created = new JSONObject();
    parent.put(key, created);
    return created;
  }

  private static boolean chatDelta(JSONObject message, String key, Object value) {
    switch (key) {
      case "content", "reasoning_content", "reasoning", "refusal" -> {
        if (value instanceof String text) return append(message, key, text);
      }
      case "function_call" -> {
        if (value instanceof JSONObject function) return chatFunction(child(message, key), function);
      }
      case "tool_calls" -> {
        if (value instanceof JSONArray calls) {
          if (!(message.get(key) instanceof JSONArray)) message.put(key, new JSONArray());
          for (Object call : calls) {
            if (!(call instanceof JSONObject item) || !chatToolCall(message.getJSONArray(key), item)) return false;
          }
          return true;
        }
      }
      default -> { }
    }
    return add(message, key, value);
  }

  private static boolean chatToolCall(JSONArray calls, JSONObject call) {
    // Calls can arrive interleaved. Without an index only a new ID starts one.
    JSONObject known = null;
    Object index = call.get("index");
    boolean identified = call.get("id") instanceof String id && !id.isEmpty();
    if (index == null && !identified) {
      if (calls.isEmpty()) return false;
      known = calls.getJSONObject(calls.size() - 1);
    } else {
      String key = index != null ? "index" : "id";
      for (Object item : calls) if (call.get(key).equals(((JSONObject) item).get(key))) known = (JSONObject) item;
    }
    if (known == null) calls.add(known = new JSONObject());
    for (var field : call.entrySet()) {
      boolean added = field.getKey().equals("function") && field.getValue() instanceof JSONObject function
          ? chatFunction(child(known, "function"), function) : add(known, field.getKey(), field.getValue());
      if (!added) return false;
    }
    return true;
  }

  private static boolean chatFunction(JSONObject known, JSONObject function) {
    for (var field : function.entrySet()) {
      boolean added = field.getKey().equals("arguments") && field.getValue() instanceof String text
          ? append(known, "arguments", text) : add(known, field.getKey(), field.getValue());
      if (!added) return false;
    }
    return true;
  }

  /** Growing text. Values are StringBuilders until serialization, so a long answer is not copied per token. */
  private static boolean append(JSONObject target, String key, String text) {
    Object known = target.get(key);
    if (known instanceof StringBuilder value) {
      value.append(text);
      return true;
    }
    if (known != null && !(known instanceof String)) return false;
    target.put(key, new StringBuilder(known == null ? "" : (String) known).append(text));
    return true;
  }

  /** Lists grow and a repeated value is the same one. Two different values could be parts or a replacement: give up. */
  private static boolean add(JSONObject target, String key, Object value) {
    Object known = target.get(key);
    if (known instanceof JSONArray list) {
      if (value instanceof JSONArray more) list.addAll(more);
      return value == null || value instanceof JSONArray;
    }
    if (known == null || "".equals(known)) {
      target.put(key, value);
      return true;
    }
    return value == null || "".equals(value) || known.equals(value);
  }

  private static JSONObject anthropic(List<JSONObject> events) {
    JSONObject message = null;
    TreeMap<Integer, JSONObject> blocks = new TreeMap<>();
    Map<Integer, StringBuilder> inputs = new TreeMap<>();
    boolean stopped = false;
    for (JSONObject event : events) {
      switch (type(event)) {
        case "message_start" -> {
          if (message != null || !(event.get("message") instanceof JSONObject start)) return null;
          message = start;
        }
        case "content_block_start" -> {
          if (!(event.get("content_block") instanceof JSONObject block)
              || blocks.put(event.getIntValue("index"), block) != null) return null;
        }
        case "content_block_delta" -> {
          JSONObject block = blocks.get(event.getIntValue("index"));
          if (block == null || !(event.get("delta") instanceof JSONObject delta)) return null;
          String field = switch (type(delta)) {
            case "text_delta" -> "text";
            case "thinking_delta" -> "thinking";
            case "signature_delta" -> "signature";
            case "input_json_delta" -> "partial_json";
            case "citations_delta" -> "citation";
            default -> null;
          };
          if (field == null) return null;
          if (field.equals("citation")) {
            if (!add(block, "citations", JSONArray.of(delta.get(field)))) return null;
          } else if (!(delta.get(field) instanceof String text)) {
            return null;
          } else if (field.equals("partial_json")) {
            inputs.computeIfAbsent(event.getIntValue("index"), i -> new StringBuilder()).append(text);
          } else if (!append(block, field, text)) {
            return null;
          }
        }
        case "message_delta" -> {
          if (message == null) return null;
          for (var entry : event.entrySet()) {
            if (entry.getKey().equals("type")) continue;
            if (entry.getKey().equals("delta") && entry.getValue() instanceof JSONObject delta) {
              message.putAll(delta);
            } else if (entry.getKey().equals("usage") && entry.getValue() instanceof JSONObject usage) {
              // Counts are totals, so a later one replaces an earlier one.
              JSONObject known = child(message, "usage");
              usage.forEach((key, count) -> { if (count != null) known.put(key, count); });
            } else {
              message.put(entry.getKey(), entry.getValue());
            }
          }
        }
        case "message_stop" -> stopped = true;
        case "content_block_stop", "ping" -> { }
        default -> { return null; }
      }
    }
    if (message == null || !stopped) return null;
    for (var input : inputs.entrySet()) {
      if (input.getValue().isEmpty()) continue;
      try { blocks.get(input.getKey()).put("input", JSON.parse(input.getValue().toString())); }
      catch (RuntimeException unfinished) { return null; }
    }
    message.put("content", new JSONArray(blocks.values()));
    return message;
  }

  /** Code Assist wraps each chunk in "response". */
  private static JSONObject geminiBody(JSONObject event) {
    return event.get("response") instanceof JSONObject body ? body : event;
  }

  private static JSONObject gemini(List<JSONObject> events) {
    JSONObject whole = new JSONObject();
    TreeMap<Integer, JSONObject> candidates = new TreeMap<>();
    boolean finished = false;
    for (JSONObject event : events) {
      for (var entry : geminiBody(event).entrySet()) {
        if (entry.getKey().equals("error")) return null;
        if (!entry.getKey().equals("candidates") || !(entry.getValue() instanceof JSONArray list)) {
          whole.put(entry.getKey(), entry.getValue());
          continue;
        }
        for (Object item : list) {
          if (!(item instanceof JSONObject candidate)) return null;
          int index = candidate.getIntValue("index");
          if (!geminiCandidate(candidates.computeIfAbsent(index, i -> new JSONObject()), candidate)) return null;
          finished |= candidate.get("finishReason") != null;
        }
      }
    }
    if (!finished) return null;
    whole.put("candidates", new JSONArray(candidates.values()));
    return whole;
  }

  private static boolean geminiCandidate(JSONObject whole, JSONObject candidate) {
    for (var entry : candidate.entrySet()) {
      String key = entry.getKey();
      Object value = entry.getValue();
      if (key.equals("content") && value instanceof JSONObject content) {
        JSONObject known = child(whole, key);
        for (var field : content.entrySet()) {
          if (field.getKey().equals("parts") && field.getValue() instanceof JSONArray parts) {
            if (!(known.get("parts") instanceof JSONArray)) known.put("parts", new JSONArray());
            for (Object part : parts) geminiPart(known.getJSONArray("parts"), part);
          } else if (!add(known, field.getKey(), field.getValue())) {
            return false;
          }
        }
      } else if (key.equals("citationMetadata") || key.equals("groundingMetadata")) {
        // It is not known whether these repeat or continue the earlier ones.
        if (!add(whole, key, value)) return false;
      } else {
        whole.put(key, value);
      }
    }
    return true;
  }

  /** Joins running text. A part with anything else, such as a thought signature, stays a part of its own. */
  private static void geminiPart(JSONArray parts, Object part) {
    if (!parts.isEmpty() && parts.getLast() instanceof JSONObject last && part instanceof JSONObject next
        && plain(last) && plain(next) && java.util.Objects.equals(last.get("thought"), next.get("thought"))) {
      append(last, "text", next.getString("text"));
    } else {
      parts.add(part);
    }
  }

  private static boolean plain(JSONObject part) {
    return part.get("text") instanceof CharSequence
        && part.keySet().stream().allMatch(key -> key.equals("text") || key.equals("thought"));
  }
}
