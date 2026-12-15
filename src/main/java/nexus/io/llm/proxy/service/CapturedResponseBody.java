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
  public CapturedResponseBody(ResponseBody body, RequestRecord record, int limit) {
    original = body;
    BodyCapture capture = new BodyCapture(limit);
    source = Okio.buffer(new ForwardingSource(body.source()) {
      private boolean finished;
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
        if (read > 0) sink.copyTo(capture, start, read);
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
  @Override public MediaType contentType() { return original.contentType(); }
  @Override public long contentLength() { return original.contentLength(); }
  @Override public BufferedSource source() { return source; }
}
