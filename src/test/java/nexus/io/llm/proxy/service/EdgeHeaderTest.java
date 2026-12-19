package nexus.io.llm.proxy.service;

import static org.junit.Assert.*;

import com.jfinal.kit.Kv;
import nexus.io.llm.proxy.model.Provider;
import okhttp3.Headers;
import okhttp3.Request;
import org.junit.Test;

public class EdgeHeaderTest {
  private static final String[] EDGE = {"CF-Ray", "cf-connecting-ip", "cf-ipcountry", "cf-visitor", "cf-warp-tag-id",
      "CDN-Loop", "X-Forwarded-For", "x-forwarded-proto", "X-Real-IP", "true-client-ip", "Forwarded", "Via"};

  private static Request forward(Provider provider) {
    Headers.Builder client = new Headers.Builder().add("x-request-id", "r1").add("OpenAI-Beta", "responses=experimental")
        .add("x-dcl-session-id", "s1");
    for (String name : EDGE) { client.add(name, "edge"); }
    Request.Builder builder = new Request.Builder().url("http://localhost/responses");
    ProxyService.headers(null, client.build(), builder, provider);
    return builder.build();
  }

  @Test
  public void dropsHeadersAddedInFrontOfTheProxy() {
    Request request = forward(new Provider());
    for (String name : EDGE) { assertNull(name, request.header(name)); }
    assertEquals("r1", request.header("x-request-id"));
    assertEquals("responses=experimental", request.header("openai-beta"));
    assertEquals("s1", request.header("x-dcl-session-id"));
  }

  @Test
  public void keepsTheSameHeaderWhenTheProviderConfiguresIt() {
    Provider provider = new Provider();
    provider.headers = Kv.by("x-forwarded-for", "configured");
    assertEquals("configured", forward(provider).header("x-forwarded-for"));
  }
}
