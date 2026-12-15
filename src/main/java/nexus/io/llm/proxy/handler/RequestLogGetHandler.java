package nexus.io.llm.proxy.handler;

import nexus.io.tio.http.common.HttpRequest;
import nexus.io.tio.http.common.HttpResponse;

public class RequestLogGetHandler {
  public HttpResponse handle(HttpRequest request) throws Exception {
    return RequestDetailHandler.detail(request, request.getParam("id"));
  }
}
