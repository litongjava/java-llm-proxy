package nexus.io.llm.proxy.service;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONWriter;
import com.jfinal.kit.Kv;
import nexus.io.jfinal.aop.Aop;
import nexus.io.llm.proxy.model.FormattedRequest;
import nexus.io.llm.proxy.model.RequestRecord;
import nexus.io.tio.http.common.sse.SseFrameReader;
import nexus.io.tio.utils.json.JsonUtils;

public class ProtocolFormatService {
  private static final byte[] DONE = "[DONE]".getBytes(java.nio.charset.StandardCharsets.UTF_8);

  public FormattedRequest format(RequestRecord record) {
    Kv request = object(record.requestBody);
    String protocol = record.protocol;
    if (request.containsKey("contents")) {
      protocol = "gemini";
    } else if (request.containsKey("input")) {
      protocol = "responses";
    } else if (request.containsKey("system") || record.path.contains("messages")) {
      protocol = "anthropic";
    }
    StringBuilder prompt = new StringBuilder();
    appendSection(prompt, "SYSTEM", request.get("system"));
    appendSection(prompt, "SYSTEM", request.get("systemInstruction"));
    appendSection(prompt, "INSTRUCTIONS", request.get("instructions"));
    Object messages = request.get("messages");
    if (messages == null) {
      messages = request.get("contents");
    }
    if (messages == null) {
      messages = request.get("input");
    }
    if (messages == null) {
      messages = request.get("prompt");
    }
    if (messages instanceof List<?> list) {
      for (Object item : list) {
        if (item instanceof Map<?, ?> message) {
          Object role = message.get("role");
          Object content = message.get("content");
          if (content == null) {
            content = message.get("parts");
          }
          appendSection(prompt, role == null ? "INPUT" : role.toString().toUpperCase(), content == null ? item : content);
          appendSection(prompt, "TOOL CALLS", message.get("tool_calls"));
        } else {
          appendSection(prompt, "INPUT", item);
        }
      }
    } else {
      appendSection(prompt, "USER", messages);
    }
    appendSection(prompt, "TOOLS", request.get("tools"));
    StringBuilder response = new StringBuilder();
    // A completed stream is stored as one JSON response.
    boolean stream = record.stream && record.responseBody != null && !record.responseBody.stripLeading().startsWith("{");
    for (Kv event : events(record.responseBody)) {
      appendResponse(response, event, stream);
    }
    if (response.isEmpty() && record.responseBody != null) {
      response.append(record.responseBody);
    }
    return new FormattedRequest(protocol, prompt.toString().strip(), response.toString().strip());
  }

  public void usage(RequestRecord record) {
    usage(record, record.responseBody);
  }

  public void usage(RequestRecord record, String body) {
    for (Kv event : events(body)) usageEvent(record, event);
  }

  Kv usageFrame(RequestRecord record, byte[] frame) {
    return usageFrame(record, frame, 0, frame.length);
  }

  Kv usageFrame(RequestRecord record, byte[] frame, int from, int size) {
    Kv event = SseFrameReader.data(frame, from, size, (bytes, offset, length) -> {
      if (length == 0 || Arrays.equals(bytes, offset, offset + length, DONE, 0, DONE.length)) return null;
      try {
        Object parsed = EventEnvelope.read(bytes, offset, length);
        return parsed instanceof Kv kv ? kv : asObject(parsed);
      } catch (RuntimeException ignored) { return Kv.create(); }
    });
    if (event == null) {
      // A few providers return a bare JSON object with an SSE content type.
      int start = from;
      while (start < from + size && Character.isWhitespace(frame[start])) start++;
      if (start < from + size && frame[start] == '{') usage(record, new String(frame, from, size, java.nio.charset.StandardCharsets.UTF_8));
      return null;
    }
    usageEvent(record, event);
    return event;
  }

  void usageEvent(RequestRecord record, Kv event) {
    if (!event.containsKey("usage") && !event.containsKey("model") && !event.containsKey("message")
        && !event.containsKey("response") && !event.containsKey("modelVersion") && !event.containsKey("usageMetadata")) return;
    Kv message = asObject(event.get("message"));
    Kv response = asObject(event.get("response"));
    String responseModel = event.getStr("model");
    if (responseModel == null) responseModel = message.getStr("model");
    if (responseModel == null) responseModel = response.getStr("model");
    if (responseModel == null) responseModel = event.getStr("modelVersion");
    if (responseModel != null && !responseModel.isBlank()) record.responseModel = responseModel;
    Kv usage = asObject(event.get("usage"));
    if (usage.isEmpty()) usage = asObject(message.get("usage"));
    if (usage.isEmpty()) usage = asObject(response.get("usage"));
    if (usage.isEmpty()) {
      Kv metadata = asObject(event.get("usageMetadata"));
      if (metadata.isEmpty()) return;
      usage = Aop.get(GeminiUsageService.class).openAi(metadata);
    }
    long input = number(usage, "prompt_tokens", "input_tokens", "promptTokenCount");
    // Anthropic reports uncached input separately; our input total includes all input categories.
    if (usage.containsKey("input_tokens") && !usage.containsKey("prompt_tokens")
        && (usage.containsKey("cache_read_input_tokens") || usage.containsKey("cache_creation_input_tokens"))) {
      input += number(usage, "cache_read_input_tokens") + number(usage, "cache_creation_input_tokens");
    }
    record.inputTokens = Math.max(record.inputTokens, input);
    record.cacheCreationTokens = Math.max(record.cacheCreationTokens, number(usage, "cache_creation_input_tokens"));
    record.outputTokens = Math.max(record.outputTokens, number(usage, "completion_tokens", "output_tokens", "candidatesTokenCount"));
    record.cachedTokens = Math.max(record.cachedTokens, number(usage, "cache_read_input_tokens", "cachedContentTokenCount"));
    record.cachedTokens = Math.max(record.cachedTokens, number(usage, "prompt_cache_hit_tokens"));
    record.cachedTokens = Math.max(record.cachedTokens, number(asObject(usage.get("prompt_tokens_details")), "cached_tokens"));
    record.cachedTokens = Math.max(record.cachedTokens, number(asObject(usage.get("input_tokens_details")), "cached_tokens"));
    record.reasoningTokens = Math.max(record.reasoningTokens, number(usage, "thoughtsTokenCount", "reasoning_tokens"));
    record.reasoningTokens = Math.max(record.reasoningTokens, number(asObject(usage.get("completion_tokens_details")), "reasoning_tokens"));
    record.reasoningTokens = Math.max(record.reasoningTokens, number(asObject(usage.get("output_tokens_details")), "reasoning_tokens"));
  }

  private void appendResponse(StringBuilder out, Kv event, boolean stream) {
    Object choices = event.get("choices");
    if (choices instanceof List<?> list) {
      for (Object item : list) {
        Kv choice = asObject(item);
        Kv message = asObject(choice.get(stream ? "delta" : "message"));
        appendText(out, message.get("reasoning_content"));
        appendText(out, message.get("content"));
        appendText(out, choice.get("text"));
        appendSection(out, "TOOL CALLS", message.get("tool_calls"));
      }
    }
    appendText(out, event.get("content"));
    Object candidates = event.get("candidates");
    if (candidates instanceof List<?> list) {
      for (Object item : list) {
        appendText(out, asObject(asObject(item).get("content")).get("parts"));
      }
    }
    String type = String.valueOf(event.get("type"));
    Object delta = event.get("delta");
    if (delta instanceof String) {
      out.append(delta);
    } else if (delta instanceof Map<?, ?> map) {
      appendText(out, map.get("text"));
      appendText(out, map.get("thinking"));
      appendText(out, map.get("partial_json"));
    }
    if ("content_block_start".equals(type)) {
      Kv block = asObject(event.get("content_block"));
      if ("tool_use".equals(block.get("type"))) {
        appendSection(out, "TOOL " + block.get("name"), block.get("input"));
      } else {
        appendText(out, block);
      }
    }
    if (stream && "response.output_item.done".equals(type)
        && "image_generation_call".equals(asObject(event.get("item")).get("type"))) {
      appendText(out, event.get("item"));
    }
    if (!stream) {
      appendText(out, event.get("output"));
      appendText(out, event.get("output_text"));
    }
    appendSection(out, "ERROR", event.get("error"));
  }

  private void appendSection(StringBuilder out, String role, Object value) {
    if (value != null) {
      out.append("\n\n## ").append(role).append("\n");
      appendText(out, value);
    }
  }

  private void appendText(StringBuilder out, Object value) {
    if (value == null) {
      return;
    }
    if (value instanceof String text) {
      out.append(text);
    } else if (value instanceof List<?> list) {
      for (Object item : list) {
        appendText(out, item);
      }
    } else if (value instanceof Map<?, ?> map) {
      String image = imageUrl(map);
      String media = mediaPlaceholder(map);
      if (image != null) {
        out.append("\n\n![Image](<").append(image).append(">)\n\n");
      } else if (media != null) {
        out.append("\n\n`").append(media).append("`\n\n");
      } else if ("function_call_output".equals(map.get("type")) && map.get("output") instanceof List<?>) {
        appendSection(out, "TOOL RESULT", map.get("output"));
      } else if (map.get("functionResponse") instanceof Map<?, ?> function && function.containsKey("parts")) {
        appendSection(out, "TOOL RESULT", function.get("response"));
        appendText(out, function.get("parts"));
      } else if (map.containsKey("text")) {
        appendText(out, map.get("text"));
      } else if (map.containsKey("content")) {
        appendText(out, map.get("content"));
      } else if (map.containsKey("parts")) {
        appendText(out, map.get("parts"));
      } else {
        out.append('\n').append(JSON.toJSONString(value, JSONWriter.Feature.PrettyFormat)).append('\n');
      }
    } else {
      out.append(value);
    }
  }

  private String mediaPlaceholder(Map<?, ?> map) {
    for (String key : List.of("file_data", "audio_url", "video_url", "file_url", "data", "url")) {
      if (map.get(key) instanceof String text && text.startsWith(RequestImageService.OMITTED)
          && text.length() < 150 && text.matches("\\[media omitted: [a-zA-Z0-9.+/,-]+, [0-9]+ base64 chars\\]")) { return text; }
    }
    for (String key : List.of("file", "input_audio", "input_video", "video_url", "source", "inlineData", "inline_data")) {
      if (map.get(key) instanceof Map<?, ?> nested) {
        String result = mediaPlaceholder(nested);
        if (result != null) { return result; }
      }
    }
    return null;
  }

  private String imageUrl(Map<?, ?> map) {
    Object url = map.get("image_url");
    if (url instanceof Map<?, ?> image) {
      url = image.get("url");
    }
    Object sourceValue = map.get("source");
    if ("image".equals(map.get("type")) && sourceValue instanceof Map<?, ?> source) {
      url = source.get("url");
      if ("base64".equals(source.get("type"))) {
        url = dataImage(source.get("media_type"), source.get("data"));
      }
    }
    Object inlineValue = map.containsKey("inlineData") ? map.get("inlineData") : map.get("inline_data");
    if (inlineValue instanceof Map<?, ?> inline) {
      url = dataImage(inline.containsKey("mimeType") ? inline.get("mimeType") : inline.get("mime_type"), inline.get("data"));
    }
    Object fileValue = map.containsKey("fileData") ? map.get("fileData") : map.get("file_data");
    if (fileValue instanceof Map<?, ?> file) {
      Object stored = file.containsKey("fileUri") ? file.get("fileUri") : file.get("file_uri");
      if (stored instanceof String path && RequestImageService.isImagePath(path)) url = path;
    }
    if ("image_generation_call".equals(map.get("type")) && map.get("result") instanceof String) {
      url = dataImage("image/" + map.get("output_format"), map.get("result"));
      if (url == null) {
        url = dataImage("image/png", map.get("result"));
      }
    }
    if (!(url instanceof String text) || text.contains("<") || text.contains(">") || text.contains("\n") || text.contains("\r")) {
      return null;
    }
    return RequestImageService.isImagePath(text) || text.matches("(?is)^(https?://.+|data:image/(png|jpeg|jpg|gif|webp|avif);base64,[a-z0-9+/=\\s]+)$") ? text : null;
  }

  private String dataImage(Object mime, Object data) {
    if (!(mime instanceof String type) || !type.matches("image/(png|jpeg|jpg|gif|webp|avif)") || !(data instanceof String text)) {
      return null;
    }
    return "data:" + type + ";base64," + text.replaceAll("\\s", "");
  }

  public List<Kv> events(String body) {
    List<Kv> result = new ArrayList<>();
    if (body == null || body.isBlank()) {
      return result;
    }
    if (body.stripLeading().startsWith("{")) {
      result.add(object(body));
      return result;
    }
    for (String block : body.replace("\r\n", "\n").split("\n\n")) {
      StringBuilder data = new StringBuilder();
      for (String line : block.split("\n")) {
        if (line.startsWith("data:")) {
          if (!data.isEmpty()) {
            data.append('\n');
          }
          String fragment = line.substring(5);
          data.append(fragment.startsWith(" ") ? fragment.substring(1) : fragment);
        }
      }
      if (!data.isEmpty() && !"[DONE]".contentEquals(data)) {
        result.add(object(data.toString()));
      }
    }
    return result;
  }

  private Kv object(String json) {
    try {
      return json == null ? Kv.create() : asObject(JSON.parse(json));
    } catch (RuntimeException e) {
      return Kv.create();
    }
  }

  private Kv asObject(Object value) {
    return value instanceof Map<?, ?> map ? Kv.create().set(map) : Kv.create();
  }

  private long number(Kv value, String... names) {
    for (String name : names) {
      Object raw = value.get(name);
      if (raw instanceof Number number) {
        return number.longValue();
      }
    }
    return 0;
  }
}
