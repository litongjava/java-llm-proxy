package nexus.io.llm.proxy.service;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.StandardOpenOption.*;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import nexus.io.llm.proxy.model.RequestRecord;
import nexus.io.tio.utils.environment.EnvUtils;

/** The threshold controls memory, not the number of bytes retained. */
final class BodyCapture extends OutputStream {
  static final int INLINE = 768 * 1024;
  private final int limit;
  private Memory memory = new Memory();
  private FileChannel file;
  private OutputStream sink = memory;
  private boolean failed;

  BodyCapture() { this(EnvUtils.getInt("proxy.capture.max-bytes", INLINE)); }
  BodyCapture(int limit) { this.limit = Math.min(INLINE, Math.max(0, limit)); }

  private static final class Memory extends ByteArrayOutputStream {
    void reserve(int required, int limit) {
      if (required > buf.length) buf = Arrays.copyOf(buf, Math.min(limit, Math.max(required, buf.length * 2)));
    }
  }

  private void prepare(int length) throws IOException {
    if (memory == null) return;
    if (length <= limit - memory.size()) {
      memory.reserve(memory.size() + length, limit);
      return;
    }
    Path path = Files.createTempFile("proxy-body-", ".tmp");
    try {
      file = FileChannel.open(path, READ, WRITE, DELETE_ON_CLOSE);
    } finally {
      if (file == null) Files.deleteIfExists(path);
    }
    sink = Channels.newOutputStream(file);
    memory.writeTo(sink);
    memory = null;
  }

  // Reserve the whole frame so the final delimiter never doubles a large payload buffer.
  void writeFrame(byte[] prefix, byte[] payload, byte[] suffix) {
    if (failed) return;
    try {
      prepare(prefix.length + payload.length + suffix.length);
      sink.write(prefix);
      sink.write(payload);
      sink.write(suffix);
    } catch (IOException e) { failed = true; }
  }

  @Override public void write(int value) {
    if (failed) return;
    try {
      prepare(1);
      sink.write(value);
    } catch (IOException e) { failed = true; }
  }

  @Override public void write(byte[] bytes) { write(bytes, 0, bytes.length); }
  @Override public void write(byte[] bytes, int start, int count) {
    if (failed) return;
    try {
      prepare(count);
      sink.write(bytes, start, count);
    } catch (IOException e) {
      failed = true; // Recording failures must not interrupt delivery.
    }
  }

  BodyCapture fork() {
    BodyCapture copy = new BodyCapture(limit);
    copy.failed = failed;
    try {
      if (file == null) memory.writeTo(copy);
      else {
        file.position(0);
        Channels.newInputStream(file).transferTo(copy);
      }
    } catch (IOException e) {
      copy.failed = true;
      failed = true;
    }
    return copy;
  }

  void finish(RequestRecord record, String... fields) {
    String text = memory == null ? null : memory.toString(UTF_8);
    for (String field : fields) {
      if (file != null) record.attach(field, file);
      assign(record, field, text);
      if (failed) {
        if (field.equals("requestBody") || field.equals("upstreamRequestBody")) record.requestTruncated = true;
        else record.responseTruncated = true;
      }
    }
    file = null; // StorageService now owns the file, including on insert failure.
    memory = null;
    sink = null;
  }

  static void assign(RequestRecord record, String field, String text) {
    switch (field) {
      case "requestBody" -> record.requestBody = text;
      case "upstreamRequestBody" -> record.upstreamRequestBody = text;
      case "responseBody" -> record.responseBody = text;
      case "upstreamResponseBody" -> record.upstreamResponseBody = text;
      default -> throw new IllegalArgumentException(field);
    }
  }

  @Override public void close() {
    if (file != null) close(file);
  }

  static void close(FileChannel file) {
    try { file.close(); } catch (IOException ignored) { }
  }
}
