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

  // A content-type peek is safe, but not a provider that already consumed a prefix.
  boolean claimStream() {
    if (finished || received != source.getBuffer().size()) return false;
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
