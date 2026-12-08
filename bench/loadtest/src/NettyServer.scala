package loadtest

import java.util.concurrent.Executors
import io.netty.bootstrap.ServerBootstrap
import io.netty.buffer.{ByteBuf, ByteBufUtil, Unpooled}
import io.netty.channel.{Channel, ChannelFutureListener, ChannelHandler, ChannelHandlerContext, ChannelInitializer, ChannelOption, MultiThreadIoEventLoopGroup, SimpleChannelInboundHandler}
import io.netty.channel.epoll.{EpollIoHandler, EpollServerSocketChannel}
import io.netty.handler.codec.ByteToMessageDecoder
import io.netty.handler.codec.http.*
import io.netty.handler.codec.http2.{Http2FrameCodecBuilder, Http2MultiplexHandler, Http2Settings, Http2StreamFrameToHttpObjectCodec}
import Endpoints.*

/** Netty with epoll, used as it is meant to be: handlers run on the event
  * loop (Netty's defaults: two loops per CPU), and blocking work is offloaded,
  * here to a virtual thread per request. HTTP/1.1, or HTTP/2 for clients that
  * start with the preface (prior knowledge).
  */
object NettyServer:
  private val blocking = Executors.newVirtualThreadPerTaskExecutor()

  def start(config: Config): Unit =
    val group = MultiThreadIoEventLoopGroup(EpollIoHandler.newFactory())
    ServerBootstrap()
      .group(group)
      .channel(classOf[EpollServerSocketChannel])
      .option(ChannelOption.SO_BACKLOG, Integer.valueOf(4096))
      .childOption(ChannelOption.TCP_NODELAY, java.lang.Boolean.TRUE)
      .childHandler(new ChannelInitializer[Channel]:
        def initChannel(ch: Channel): Unit = ch.pipeline().addLast(Detect(config))
      )
      .bind("::", config.port)
      .sync()

  /** Picks HTTP/1.1 or HTTP/2 from the first bytes of the connection. */
  private final class Detect(config: Config) extends ByteToMessageDecoder:
    private val Preface = "PRI ".getBytes("US-ASCII")

    def decode(ctx: ChannelHandlerContext, in: ByteBuf, out: java.util.List[AnyRef]): Unit =
      if in.readableBytes() >= Preface.length then
        val h2 = (0 until Preface.length).forall(i => in.getByte(in.readerIndex() + i) == Preface(i))
        val p = ctx.pipeline()
        if h2 then
          // the multiplexer needs the codec in place when it is added
          p.addAfter(ctx.name(), "h2-codec",
            Http2FrameCodecBuilder.forServer()
              .initialSettings(Http2Settings.defaultSettings().maxConcurrentStreams(100))
              .build()
          )
          p.addAfter("h2-codec", null, Http2MultiplexHandler(new ChannelInitializer[Channel]:
            def initChannel(ch: Channel): Unit =
              ch.pipeline()
                .addLast(Http2StreamFrameToHttpObjectCodec(true))
                .addLast(HttpObjectAggregator(1024 * 1024))
                .addLast(Handler(config))
          ))
        else
          p.addAfter(ctx.name(), null, Handler(config))
          p.addAfter(ctx.name(), null, HttpObjectAggregator(1024 * 1024))
          p.addAfter(ctx.name(), null, HttpServerCodec())
        p.remove(this) // passes on what it has buffered

  private final class Handler(config: Config) extends SimpleChannelInboundHandler[FullHttpRequest]:
    def channelRead0(ctx: ChannelHandlerContext, req: FullHttpRequest): Unit =
      val keepAlive = HttpUtil.isKeepAlive(req)
      val q = req.uri.indexOf('?')
      val path = if q < 0 then req.uri else req.uri.substring(0, q)
      (req.method.name, path) match
        case ("GET", "/plaintext") => send(ctx, keepAlive, 200, Text, Unpooled.wrappedBuffer(Hello))
        case ("POST", "/echo") => send(ctx, keepAlive, 200, Binary, req.content.retain())
        case ("GET", "/wait") =>
          blocking.execute: () =>
            Thread.sleep(config.waitMillis)
            send(ctx, keepAlive, 200, Text, Unpooled.wrappedBuffer(Ok))
        case _ => send(ctx, keepAlive, 404, Text, Unpooled.wrappedBuffer(NotFound))

    private def send(ctx: ChannelHandlerContext, keepAlive: Boolean, status: Int, contentType: String, body: ByteBuf): Unit =
      val res = DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.valueOf(status), body)
      res.headers
        .set(HttpHeaderNames.CONTENT_TYPE, contentType)
        .setInt(HttpHeaderNames.CONTENT_LENGTH, body.readableBytes())
      if keepAlive then ctx.writeAndFlush(res)
      else
        res.headers.set(HttpHeaderNames.CONNECTION, HttpHeaderValues.CLOSE)
        ctx.writeAndFlush(res).addListener(ChannelFutureListener.CLOSE)

    override def exceptionCaught(ctx: ChannelHandlerContext, cause: Throwable): Unit =
      ctx.close()
