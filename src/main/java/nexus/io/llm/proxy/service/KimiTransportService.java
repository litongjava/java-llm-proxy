package nexus.io.llm.proxy.service;

import java.util.Locale;
import nexus.io.llm.proxy.model.Provider;

final class KimiTransportService {
  private KimiTransportService() { }

  static boolean supports(Provider provider) {
    return "oauth".equals(provider.authType) && ("kimi".equals(provider.upstreamType) || "kimi-ai".equals(provider.upstreamType));
  }

  static String upstreamModel(String model) {
    String name = model.trim();
    int suffix = name.endsWith(")") ? name.lastIndexOf('(') : -1;
    String base = (suffix < 0 ? name : name.substring(0, suffix)).trim().toLowerCase(Locale.ROOT);
    if (base.endsWith("[1m]")) { base = base.substring(0, base.length() - 4); }
    if (base.startsWith("kimi-")) { base = base.substring(5); }
    String upstream = switch (base) {
      case "k2.8", "k2.8-code", "k2.8-preview", "k2.7-code", "for-coding" -> "kimi-for-coding";
      case "k2.7-code-highspeed", "for-coding-highspeed" -> "kimi-for-coding-highspeed";
      default -> base;
    };
    return suffix < 0 ? upstream : upstream + name.substring(suffix);
  }

  static boolean skipClientHeader(String name, String protocol) {
    String lower = name.toLowerCase(Locale.ROOT);
    return lower.equals("accept") || lower.equals("originator") || lower.startsWith("x-msh-")
        || lower.startsWith("x-dcl-") || lower.startsWith("x-opencode-") || lower.startsWith("x-stainless-")
        || (lower.startsWith("anthropic-") && !"anthropic".equals(protocol));
  }
}
