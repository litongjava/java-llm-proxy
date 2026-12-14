package nexus.io.llm.proxy.service;

import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URI;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import com.jfinal.kit.Kv;
import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.codec.http.DefaultHttpHeaders;
import io.netty.handler.codec.http.HttpClientCodec;
import io.netty.handler.codec.http.HttpContent;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketClientProtocolConfig;
import io.netty.handler.codec.http.websocketx.WebSocketClientProtocolHandler;
import io.netty.handler.codec.http.websocketx.WebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketFrameAggregator;
import io.netty.handler.codec.http.websocketx.extensions.WebSocketClientExtensionHandler;
import io.netty.handler.codec.http.websocketx.extensions.compression.PerMessageDeflateClientExtensionHandshaker;
import io.netty.handler.proxy.HttpProxyHandler;
import io.netty.handler.proxy.Socks5ProxyHandler;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.resolver.NoopAddressResolverGroup;
import io.netty.util.ReferenceCountUtil;
import nexus.io.tio.utils.environment.EnvUtils;
import okhttp3.Request;

/** One upstream connection. Network callbacks only hand off owned data to the session worker. */
final class WebSocketUpstream extends SimpleChannelInboundHandler<WebSocketFrame> {
  interface Listener {
    void received(WebSocketUpstream source, byte[] payload, boolean binary);
    void lost(WebSocketUpstream source);
  }

  record Handshake(int status, Kv headers, String body) {}
  private static final MultiThreadIoEventLoopGroup IO = new MultiThreadIoEventLoopGroup(2,
      Thread.ofPlatform().daemon().name("websocket-io-", 0).factory(), NioIoHandler.newFactory());
  private final CompletableFuture<Handshake> handshake;
  private final Listener listener;
  private final Channel channel;
  private Kv headers = Kv.create();
  private final long opened = System.nanoTime();
  private int pendingReads;

  WebSocketUpstream(Request request, String proxyUrl, boolean compression, Listener listener,
      CompletableFuture<Handshake> handshake) throws Exception {
    this.listener = listener;
    this.handshake = handshake;
    URI uri = URI.create(request.url().toString().replaceFirst("^http", "ws"));
    String host = request.url().host();
    int port = request.url().port();
    int max = EnvUtils.getInt("server.websocket.max-message-size", 33554432);
    DefaultHttpHeaders custom = new DefaultHttpHeaders();
    request.headers().forEach(pair -> custom.set(pair.getFirst(), pair.getSecond()));
    // Extensions are negotiated per hop, never inherited from the client or provider headers.
    custom.remove("Sec-WebSocket-Extensions");
    WebSocketClientProtocolConfig protocol = WebSocketClientProtocolConfig.newBuilder()
        .webSocketUri(uri).customHeaders(custom).generateOriginHeader(false).maxFramePayloadLength(max).allowExtensions(compression)
        .handshakeTimeoutMillis(30000).build();
    SslContext tls = request.url().isHttps() ? SslContextBuilder.forClient().endpointIdentificationAlgorithm("HTTPS").build() : null;
    ManagementHttpService.OutboundProxy outbound = ManagementHttpService.outboundProxy(proxyUrl);
    Proxy proxy = outbound.proxy();
    InetSocketAddress address = (InetSocketAddress) proxy.address();
    // Resolve on the virtual worker, never on a network loop. Proxied target DNS belongs to the proxy.
    InetSocketAddress proxyAddress = address == null ? null : new InetSocketAddress(address.getHostString(), address.getPort());
    InetSocketAddress target = address == null ? new InetSocketAddress(host, port) : InetSocketAddress.createUnresolved(host, port);
    channel = new Bootstrap().group(IO).channel(NioSocketChannel.class).resolver(NoopAddressResolverGroup.INSTANCE)
        .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 20000).handler(new ChannelInitializer<Channel>() {
          @Override protected void initChannel(Channel ch) {
            var pipeline = ch.pipeline();
            if (proxy.type() == Proxy.Type.SOCKS) {
              pipeline.addLast(new Socks5ProxyHandler(proxyAddress));
            } else if (proxy.type() == Proxy.Type.HTTP) {
              DefaultHttpHeaders tunnel = new DefaultHttpHeaders();
              if (outbound.authorization() != null) { tunnel.set("Proxy-Authorization", outbound.authorization()); }
              pipeline.addLast(new HttpProxyHandler(proxyAddress, tunnel));
            }
            if (tls != null) { pipeline.addLast(tls.newHandler(ch.alloc(), host, port)); }
            pipeline.addLast(new HttpClientCodec(), new UpgradeHeaders(), new HttpObjectAggregator(65536));
            if (compression) {
              // Offer only RFC 7692. Bound inflation before aggregating decompressed fragments.
              pipeline.addLast(new WebSocketClientExtensionHandler(
                  new PerMessageDeflateClientExtensionHandshaker(6, false, 15, true, false, max)));
            }
            pipeline.addLast(new WebSocketClientProtocolHandler(protocol), new WebSocketFrameAggregator(max), WebSocketUpstream.this);
          }
        }).connect(target).channel();
    channel.closeFuture().addListener(done -> {
      handshake.complete(new Handshake(502, headers, ""));
      listener.lost(this);
    });
  }

  // Capture the status before the protocol handler converts rejected upgrades into exceptions.
  private final class UpgradeHeaders extends ChannelInboundHandlerAdapter {
    private int rejected;
    private final Utf8Capture body = new Utf8Capture();

    @Override public void channelRead(ChannelHandlerContext ctx, Object msg) {
      if (msg instanceof HttpResponse response) {
        response.headers().forEach(pair -> headers.set(pair.getKey().toLowerCase(java.util.Locale.ROOT), pair.getValue()));
        headers = HeaderService.redact(headers);
        if (response.status().code() != 101) {
          rejected = response.status().code();
          // Some gateways send a refusal without a length or EOF. Give the error body a short
          // chance to identify a model error, not the full silent-upgrade deadline.
          ctx.executor().schedule(() -> finishRejection(ctx), 200, TimeUnit.MILLISECONDS);
        } else {
          ctx.pipeline().remove(this);
        }
      }
      if (rejected != 0) {
        // A rejected upgrade can be a real model error. Inspect a bounded body, never log it.
        if (msg instanceof HttpContent chunk) {
          var content = chunk.content();
          int count = Math.min(content.readableBytes(), 65536 - body.size());
          body.writeBytes(ByteBufUtil.getBytes(content, content.readerIndex(), count));
        }
        boolean done = msg instanceof LastHttpContent || body.size() == 65536 || ResponsesWebSocketSupport.accountError(rejected);
        ReferenceCountUtil.release(msg);
        if (done) { finishRejection(ctx); }
        return;
      }
      ctx.fireChannelRead(msg);
    }

    private void finishRejection(ChannelHandlerContext ctx) {
      if (handshake.isDone()) { return; }
      handshake.complete(new Handshake(rejected, headers, body.utf8()));
      ctx.close();
    }
  }

  @Override public void userEventTriggered(ChannelHandlerContext ctx, Object event) {
    if (event == WebSocketClientProtocolHandler.ClientHandshakeStateEvent.HANDSHAKE_COMPLETE) {
      handshake.complete(new Handshake(101, headers, ""));
    }
    ctx.fireUserEventTriggered(event);
  }

  @Override protected void channelRead0(ChannelHandlerContext ctx, WebSocketFrame frame) {
    if (frame instanceof TextWebSocketFrame || frame instanceof BinaryWebSocketFrame) {
      // One TCP read can yield several frames. Resume only after the worker drains the batch.
      if (++pendingReads == 1) { ctx.channel().config().setAutoRead(false); }
      listener.received(this, ByteBufUtil.getBytes(frame.content()), frame instanceof BinaryWebSocketFrame);
    }
  }

  @Override public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) { ctx.close(); }

  boolean upgrading() { return !handshake.isDone(); }
  void resume() {
    channel.eventLoop().execute(() -> {
      if (--pendingReads == 0) { channel.config().setAutoRead(true); }
    });
  }
  boolean reusable() { return channel.isActive() && withinLifetime(System.nanoTime() - opened); }
  static boolean withinLifetime(long age) { return age < TimeUnit.MINUTES.toNanos(55); }
  void send(String message) { channel.writeAndFlush(new TextWebSocketFrame(message)).addListener(ChannelFutureListener.CLOSE_ON_FAILURE); }
  void send(byte[] bytes) { channel.writeAndFlush(new BinaryWebSocketFrame(Unpooled.wrappedBuffer(bytes))).addListener(ChannelFutureListener.CLOSE_ON_FAILURE); }
  void cancel() { channel.close(); }
}
