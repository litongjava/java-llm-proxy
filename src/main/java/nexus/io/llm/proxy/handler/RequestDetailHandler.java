package nexus.io.llm.proxy.handler;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import nexus.io.jfinal.aop.Aop;
import nexus.io.llm.proxy.service.ManagementService;
import nexus.io.llm.proxy.validation.ProxyParameterValidator;
import nexus.io.model.body.RespBodyVo;
import nexus.io.tio.boot.http.TioRequestContext;
import nexus.io.tio.core.Tio;
import nexus.io.tio.http.common.HttpRequest;
import nexus.io.tio.http.common.HttpResponse;
import nexus.io.tio.http.common.ResponseHeaderKey;
import nexus.io.tio.http.server.util.SseEmitter;

public class RequestDetailHandler {
  public HttpResponse handle(HttpRequest request) throws Exception {
    return detail(request, ProxyParameterValidator.id(request.getParam("id")));
  }

  static HttpResponse detail(HttpRequest request, String id) {
    HttpResponse response = TioRequestContext.getResponse();
    var channel = request.getChannelContext();
    boolean keepAlive = response.isKeepConnection();
    try {
      Object data = Aop.get(ManagementService.class).detail(id, () -> {
        response.setSend(false);
        response.setSkipGzipped(true);
        // Honor Connection: close only after the terminating chunk, not after the headers.
        response.setStream(true);
        response.setKeepConnection(true);
        response.removeHeaders(ResponseHeaderKey.Connection);
        response.setContentType("application/json;charset=UTF-8");
        response.addHeader("Transfer-Encoding", "chunked");
        if (!Tio.bSend(channel, response)) throw new IllegalStateException("Client disconnected");
        OutputStream chunks = new OutputStream() {
          @Override public void write(int b) { throw new UnsupportedOperationException(); }
          @Override public void write(byte[] bytes, int offset, int length) throws IOException {
            byte[] chunk = length == bytes.length ? bytes : Arrays.copyOfRange(bytes, offset, offset + length);
            if (!SseEmitter.pushChunk(channel, chunk)) throw new IOException("Client disconnected");
          }
        };
        return new BufferedWriter(new OutputStreamWriter(new BufferedOutputStream(chunks, 65536), StandardCharsets.UTF_8));
      });
      if (response.isSend()) return response.respond(RespBodyVo.ok(data));
      if (!SseEmitter.pushChunk(channel, new byte[0]) || !keepAlive) Tio.remove(channel, "Detail sent");
      return response;
    } catch (RuntimeException failure) {
      if (response.isSend()) throw failure;
      Tio.remove(channel, "Incomplete detail");
      return response;
    }
  }
}

