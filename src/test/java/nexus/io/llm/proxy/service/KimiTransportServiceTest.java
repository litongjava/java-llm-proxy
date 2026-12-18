package nexus.io.llm.proxy.service;

import com.jfinal.kit.Kv;
import nexus.io.llm.proxy.model.Provider;
import org.junit.Test;
import static org.junit.Assert.*;

public class KimiTransportServiceTest {
  @Test public void usesKimiModelIdsOnlyForKimiAccounts() {
    Provider provider = new Provider();
    provider.upstreamType = "kimi";
    OAuthTransportService transport = new OAuthTransportService();
    String model = "kimi-k3.1-pro";
    Kv payload = Kv.create().set("model", model);
    assertEquals(model, transport.payload(provider, payload, model, "/responses").getStr("model"));
    provider.authType = "oauth";
    assertEquals("k3.1-pro", transport.payload(provider, payload, model, "/responses").getStr("model"));
    assertEquals("k3(1024)", KimiTransportService.upstreamModel("Kimi-K3[1m](1024)"));
    assertEquals("kimi-for-coding", KimiTransportService.upstreamModel("kimi-k2.8-preview"));
    assertEquals("kimi-for-coding-highspeed", KimiTransportService.upstreamModel("k2.7-code-highspeed"));
    assertEquals("kimi-for-coding", KimiTransportService.upstreamModel("kimi-for-coding"));
  }
}
