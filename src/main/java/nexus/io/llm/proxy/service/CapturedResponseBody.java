package nexus.io.llm.proxy.service;

import java.io.IOException;
import nexus.io.llm.proxy.model.RequestRecord;
import okhttp3.MediaType;
import okhttp3.ResponseBody;
import okio.Buffer;
import okio.BufferedSource;
import okio.ForwardingSource;
import okio.Okio;

/** Captures upstream bytes before provider unwrapping and protocol conversion. */
public class CapturedResponseBody extends ResponseBody {
  private final ResponseBody original;
  private final BufferedSource source;
  private final BodyCapture capture;
  private long received;
  private boolean finished;

  public CapturedResponseBody(ResponseBody body, RequestRecord record, int limit) {
    original = body;
    capture = new BodyCapture(limit);
    source = Okio.buffer(new ForwardingSource(body.source()) {
      private void finish() {
        if (!finished) {
          finished = true;
          capture.finish(record, "upstreamResponseBody");
        }
      }

      @Override
      public long read(Buffer sink, long count) throws IOException {
        long start = sink.size();
        long read = super.read(sink, count);
        if (read > 0) {
          sink.copyTo(capture, start, read);
          received += read;
        }
        if (read < 0) finish();
        return read;
      }
      @Override
      public void close() throws IOException {
        finish();
        super.close();
      }
    });
  }

  // bytes() has already finalized the upstream capture. A consumed prefix or a failed
  // spill makes it unsuitable as a copy of the returned bytes.
  boolean capturedAll(RequestRecord record, int length) {
    return finished && received == length && !record.responseTruncated;
  }

  boolean shareBuffered(RequestRecord record, byte[] original, byte[] delivered) {
    // Converters and interceptors return a new array, even for same-length edits.
    if (original != delivered || !capturedAll(record, original.length)) return false;
    var file = record.captures().get("upstreamResponseBody");
    var buffer = record.bufferedResponses().get("upstreamResponseBody");
    if (file != null) record.attach("responseBody", file);
    else if (buffer != null) record.attachResponse("responseBody", buffer);
    else if (record.upstreamResponseBody != null) record.responseBody = record.upstreamResponseBody;
    else return false;
    return true;
  }

  // A content-type peek is safe, but not a provider that already consumed a prefix.
  boolean claimStream() {
    if (finished || received != source.getBuffer().size()) return false;
    capture.expectLength(original.contentLength());
    finished = true; // The forwarding loop now owns finalization, even for an unterminated last event.
    return true;
  }

  void finishStream(RequestRecord record, long forwarded) {
    if (forwarded == received) {
      capture.finish(record, "responseBody", "upstreamResponseBody");
    } else {
      // On interruption Okio may already have read part of the next event.
      capture.fork(forwarded).finish(record, "responseBody");
      capture.finish(record, "upstreamResponseBody");
    }
  }

  @Override public MediaType contentType() { return original.contentType(); }
  @Override public long contentLength() { return original.contentLength(); }
  @Override public BufferedSource source() { return source; }
}
