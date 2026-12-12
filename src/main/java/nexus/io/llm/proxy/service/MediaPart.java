package nexus.io.llm.proxy.service;

import java.net.URI;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import com.jfinal.kit.Kv;
import nexus.io.model.exception.BusinessException;

/** Cross-protocol attachment. Keep encoded bytes opaque; never fetch a caller's URL. */
record MediaPart(String mime, String data, String url, String filename, String fileId) {
  static MediaPart read(Kv part) {
    String type = ProxyJson.text(part, "type", "");
    if ("file".equals(type) || "input_file".equals(type)) {
      Kv file = "file".equals(type) ? ProxyJson.object(part.get("file")) : part;
      String name = file.getStr("filename");
      String mime = name != null && name.toLowerCase(Locale.ROOT).endsWith(".pdf") ? "application/pdf" : null;
      if (file.get("file_id") != null) { return new MediaPart(mime, null, null, name, file.getStr("file_id")); }
      String raw = file.getStr("file_data");
      if (raw != null && !raw.startsWith("data:")) { return inline(mime, raw, name); }
      return location(raw == null ? file.getStr("file_url") : raw, mime, name);
    }
    if ("input_audio".equals(type)) {
      Kv audio = part.containsKey("input_audio") ? ProxyJson.object(part.get("input_audio")) : part;
      if (audio.containsKey("data")) {
        String format = ProxyJson.text(audio, "format", "");
        require(format.equals("wav") || format.equals("mp3"), "Expected wav or mp3 audio format");
        return inline(format.equals("mp3") ? "audio/mpeg" : "audio/wav", audio.getStr("data"), null);
      }
      MediaPart audioPart = location(part.getStr("audio_url"), null, null);
      require(audioPart.is("audio"), "Expected an audio data URL");
      return audioPart;
    }
    if ("video_url".equals(type) || "input_video".equals(type)) {
      Object video = part.get("video_url");
      return location(video instanceof String s ? s : ProxyJson.object(video).getStr("url"), null, null);
    }
    if ("input_video_reference".equals(type)) {
      throw new BusinessException(400, "UNSUPPORTED_MEDIA", "Video references require a native Responses upstream");
    }
    if ("document".equals(type) || "audio".equals(type) || "video".equals(type)) {
      Kv source = ProxyJson.object(part.get("source"));
      String mime = source.getStr("media_type");
      if ("base64".equals(source.getStr("type"))) { return inline(mime, source.getStr("data"), null); }
      if ("url".equals(source.getStr("type"))) { return location(source.getStr("url"), mime, null); }
      throw new BusinessException(400, "UNSUPPORTED_MEDIA", "This document source requires its native upstream");
    }
    for (String key : List.of("inlineData", "inline_data", "fileData", "file_data")) {
      if (!(part.get(key) instanceof Map<?, ?>)) { continue; }
      Kv file = ProxyJson.object(part.get(key));
      String mime = ProxyJson.text(file, "mimeType", file.getStr("mime_type"));
      if (key.startsWith("inline")) { return inline(mime, file.getStr("data"), file.getStr("displayName")); }
      return location(ProxyJson.text(file, "fileUri", file.getStr("file_uri")), mime, null);
    }
    return null;
  }

  private static MediaPart inline(String mime, String data, String name) {
    require(mime != null && mime.contains("/") && data != null && !data.isBlank(), "Expected media MIME type and base64 data");
    return new MediaPart(mime, data, null, name, null);
  }

  private static MediaPart location(String url, String mime, String name) {
    require(url != null && !url.isBlank(), "Missing media URL or unsupported provider-local file ID");
    if (url.startsWith("data:")) {
      int end = url.indexOf(";base64,");
      require(end > 5, "Expected a base64 media data URL");
      return inline(url.substring(5, end), url.substring(end + 8), name);
    }
    try {
      URI uri = URI.create(url);
      require(uri.getHost() != null && ("https".equals(uri.getScheme()) || "http".equals(uri.getScheme())
          || "gs".equals(uri.getScheme())), "Unsupported media URL");
      String path = uri.getPath().toLowerCase(Locale.ROOT);
      if (mime == null && path.endsWith(".pdf")) { mime = "application/pdf"; }
      if (mime == null && path.endsWith(".mp4")) { mime = "video/mp4"; }
      if (mime == null && path.endsWith(".webm")) { mime = "video/webm"; }
    } catch (IllegalArgumentException invalid) { throw new BusinessException(400, "INVALID_MEDIA", "Invalid media URL"); }
    return new MediaPart(mime, null, url, name, null);
  }

  private static void require(boolean ok, String message) {
    BusinessException.require(ok, 400, "INVALID_MEDIA", message);
  }

  private boolean is(String kind) { return mime != null && mime.startsWith(kind + "/"); }
  private String location() { return data == null ? url : "data:" + mime + ";base64," + data; }

  private Kv file() {
    Kv file = Kv.create();
    if (fileId != null) { return file.set("file_id", fileId); }
    if (url != null) { return file.set("file_url", url); }
    String extension = mime.substring(mime.indexOf('/') + 1);
    return file.set("filename", filename == null ? "attachment." + extension : filename).set("file_data", location());
  }

  Kv responses() {
    if (is("image")) { return Kv.create().set("type", "input_image").set("image_url", location()); }
    if (is("audio")) {
      require(data != null, "Responses audio requires inline bytes");
      return Kv.create().set("type", "input_audio").set("audio_url", location());
    }
    return file().set("type", "input_file");
  }

  Kv chat() {
    if (is("image")) { return Kv.create().set("type", "image_url").set("image_url", Kv.create().set("url", location())); }
    if (is("audio")) {
      String format = switch (mime) {
        case "audio/wav", "audio/x-wav" -> "wav";
        case "audio/mpeg", "audio/mp3" -> "mp3";
        default -> null;
      };
      require(format != null && data != null, "Chat audio requires inline WAV or MP3");
      return Kv.create().set("type", "input_audio").set("input_audio", Kv.create().set("data", data).set("format", format));
    }
    if (is("video")) { return Kv.create().set("type", "video_url").set("video_url", Kv.create().set("url", location())); }
    require(url == null, "Chat files require inline data or a file ID");
    return Kv.create().set("type", "file").set("file", file());
  }

  Kv gemini() {
    require(fileId == null, "Cannot convert a provider-local file ID to Gemini");
    Kv file = Kv.create();
    if (mime != null) { file.set("mimeType", mime); }
    return data == null ? Kv.create().set("fileData", file.set("fileUri", url))
        : Kv.create().set("inlineData", file.set("data", data));
  }

  Kv anthropic() {
    require(fileId == null && (is("image") || "application/pdf".equals(mime) || (mime == null && url != null)),
        "Anthropic conversion supports images and PDF documents, not audio, video or provider-local IDs");
    Kv source = data == null ? Kv.create().set("type", "url").set("url", url)
        : Kv.create().set("type", "base64").set("media_type", mime).set("data", data);
    return Kv.create().set("type", is("image") ? "image" : "document").set("source", source);
  }
}
