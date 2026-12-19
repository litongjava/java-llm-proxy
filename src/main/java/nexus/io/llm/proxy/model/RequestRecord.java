package nexus.io.llm.proxy.model;

import lombok.Data;
import java.nio.channels.FileChannel;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

import com.jfinal.kit.Kv;
import nexus.io.tio.utils.hutool.FastByteArrayOutputStream;

@Data
public class RequestRecord implements Cloneable {
  public String id;
  public long timestamp;
  public String method;
  public String transport = "http";
  public String upstreamTransport;
  public String fallbackReason;
  public boolean incremental;
  public String path;
  public String protocol;
  public String model;
  public String requestedModel;
  public String responseModel;
  public String reasoningEffort;
  public String provider;
  public String apiKeyName;
  public String source;
  public String originator;
  public String session_id;
  public String thread_id;
  public boolean stream;
  public int status;
  public long durationMs;
  public long firstByteMs;
  public long inputTokens;
  public long outputTokens;
  public long cachedTokens;
  public long cacheCreationTokens;
  public long reasoningTokens;
  public double cost;
  public Kv requestHeaders = Kv.create();
  public String requestBody;
  public Kv upstreamRequestHeaders = Kv.create();
  public String upstreamRequestBody;
  public Kv upstreamResponseHeaders = Kv.create();
  public String upstreamResponseBody;
  public Kv responseHeaders = Kv.create();
  public String responseBody;
  public boolean requestTruncated;
  public boolean responseTruncated;
  public String error;

  // Per-request ownership; never expose open files as JSON bean properties.
  @lombok.Getter(lombok.AccessLevel.NONE) @lombok.Setter(lombok.AccessLevel.NONE)
  private transient Map<String, FileChannel> files;

  public void attach(String field, FileChannel file) {
    if (files == null) files = new HashMap<>();
    files.put(field, file);
  }

  public Map<String, FileChannel> captures() {
    return files == null ? Map.of() : files;
  }

  // Already encoded in the database's zlib chunk format. A retry can replace just the upstream copy.
  @lombok.Getter(lombok.AccessLevel.NONE) @lombok.Setter(lombok.AccessLevel.NONE)
  private transient Map<String, byte[][]> packedRequests;

  public void packRequest(String field, byte[][] chunks) {
    if (chunks == null) {
      if (packedRequests != null) packedRequests.remove(field);
      return;
    }
    if (packedRequests == null) packedRequests = new LinkedHashMap<>();
    packedRequests.put(field, chunks);
  }

  public Map<String, byte[][]> packedRequests() {
    return packedRequests == null ? Map.of() : packedRequests;
  }

  // Keep large streamed responses as UTF-8 until both sides and the final status are known.
  @lombok.Getter(lombok.AccessLevel.NONE) @lombok.Setter(lombok.AccessLevel.NONE)
  private transient Map<String, FastByteArrayOutputStream> bufferedResponses;

  public void attachResponse(String field, FastByteArrayOutputStream bytes) {
    if (bufferedResponses == null) bufferedResponses = new HashMap<>();
    bufferedResponses.put(field, bytes);
  }

  public Map<String, FastByteArrayOutputStream> bufferedResponses() {
    return bufferedResponses == null ? Map.of() : bufferedResponses;
  }

  /** Puts {@code text} in the place of a captured response body. */
  public void replaceResponse(String field, String text) {
    if (files != null) {
      FileChannel file = files.remove(field);
      // Both bodies may share one file.
      if (file != null && !files.containsValue(file)) {
        try { file.close(); } catch (java.io.IOException ignored) { }
      }
    }
    if (bufferedResponses != null) {
      if (released == null) released = new java.util.ArrayList<>();
      var bytes = bufferedResponses.remove(field);
      if (bytes != null) released.add(bytes);
    }
    if (field.equals("responseBody")) responseBody = text;
    else upstreamResponseBody = text;
  }

  // Replaced buffers still go back to their pool when the request ends.
  @lombok.Getter(lombok.AccessLevel.NONE) @lombok.Setter(lombok.AccessLevel.NONE)
  private transient java.util.List<FastByteArrayOutputStream> released;

  public java.util.List<FastByteArrayOutputStream> replacedResponses() {
    return released == null ? java.util.List.of() : released;
  }

  /** Shallow copy for persistence; body strings and headers are never edited in place. */
  public RequestRecord copy() {
    try {
      return (RequestRecord) super.clone();
    } catch (CloneNotSupportedException impossible) {
      throw new AssertionError(impossible);
    }
  }
}
