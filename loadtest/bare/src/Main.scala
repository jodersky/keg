package loadtest.bare

import java.util.concurrent.{CountDownLatch, Executors}

// HTTP servers without keg, for comparison with keg's load test server. All
// of them serve the same endpoints (except /params, which measures keg's
// router), with a fixed-length body, and run the handler the same way:
// after reading the whole request body.
//
// Run with --help for options. Once the server accepts connections, a single
// line starting with "listening on" is printed to stdout.

case class Message(message: String) derives upickle.default.ReadWriter

final class Reply(val status: Int, val contentType: String, val body: Array[Byte])

private val HelloText = "Hello, World!".getBytes("UTF-8")
private val Text = "text/plain; charset=UTF-8"
private val Json = "application/json; charset=UTF-8"

/** The application: what keg's endpoints of the same paths do. */
def respond(method: String, target: String, body: Array[Byte]): Reply =
  val path = target.indexOf('?') match
    case -1 => target
    case i => target.substring(0, i)
  (method, path) match
    case ("GET", "/plaintext") => Reply(200, Text, HelloText)
    case ("GET", "/json" | "/json/buffered") =>
      Reply(200, Json, upickle.default.writeToByteArray(Message("Hello, World!")))
    case ("POST", "/json") =>
      try Reply(200, Json, upickle.default.writeToByteArray(upickle.default.read[Message](body)))
      catch case _: Exception => Reply(400, Text, "invalid JSON".getBytes("UTF-8"))
    case ("POST", "/echo") => Reply(200, "application/octet-stream", body)
    case _ => Reply(404, Text, "not found".getBytes("UTF-8"))

val servers = Seq(
  "httpd", "undertow",
  "netty-nio-loop", "netty-nio-offload", "netty-epoll-loop", "netty-epoll-offload"
)

@clip.command(name = "loadtest-bare", help = "HTTP servers without keg, for load tests.")
def app(
  @clip.arg("--server", help = s"Server to run: ${servers.mkString(", ")}")
  server: String = "httpd",
  @clip.arg("--host", help = "Address to listen on")
  host: String = "::",
  @clip.arg("--port", help = "Port to listen on")
  port: Int = 8080
): Unit =
  server match
    case "httpd" => Httpd.start(host, port)
    case "undertow" => UndertowServer.start(host, port)
    case s"netty-$io-$mode" if Set("nio", "epoll")(io) && Set("loop", "offload")(mode) =>
      NettyServer.start(host, port, epoll = io == "epoll", offload = mode == "offload")
    case other => clip.abort(s"unknown server '$other', available: ${servers.mkString(", ")}", 2)
  println(s"listening on $server port $port")
  System.out.flush()
  CountDownLatch(1).await() // until killed

def main(args: Array[String]): Unit = clip.main(this, args)

/** keg's own server; a thread per connection (virtual threads). */
object Httpd:
  import keg.httpd.*

  def start(host: String, port: Int): Unit =
    val handler: (Request, Response) => Unit = (req, res) =>
      val in = req.body()
      val body = try in.readAllBytes() finally in.close()
      val reply = respond(req.method(), req.target(), body)
      res.status(reply.status)
      res.header("content-type", reply.contentType)
      res.contentLength(reply.body.length.toLong)
      val out = res.body()
      out.write(reply.body)
      out.close()
    HttpServer(handler, Seq(Listener.Tcp(host, port))).start()

/** Undertow, with handlers in blocking mode on its worker pool: how a
  * blocking handler is served with Undertow. The pool is sized as in keg's
  * Undertow transport.
  */
object UndertowServer:
  import io.undertow.Undertow
  import io.undertow.server.{HttpHandler, HttpServerExchange}
  import io.undertow.server.handlers.BlockingHandler
  import io.undertow.util.Headers

  def start(host: String, port: Int): Unit =
    val handler = new HttpHandler:
      def handleRequest(exchange: HttpServerExchange): Unit =
        val body = exchange.getInputStream.readAllBytes()
        val path = exchange.getRequestURI + (if exchange.getQueryString.isEmpty then "" else "?" + exchange.getQueryString)
        val reply = respond(exchange.getRequestMethod.toString, path, body)
        exchange.setStatusCode(reply.status)
        exchange.getResponseHeaders.put(Headers.CONTENT_TYPE, reply.contentType)
        exchange.getResponseHeaders.put(Headers.CONTENT_LENGTH, reply.body.length.toLong)
        exchange.getOutputStream.write(reply.body)
    val cpus = Runtime.getRuntime.availableProcessors
    Undertow.builder()
      .addHttpListener(port, host)
      .setWorkerThreads(math.max(200, 16 * cpus))
      .setWorkerOption(org.xnio.Options.WORKER_TASK_CORE_THREADS, 2 * cpus)
      .setHandler(BlockingHandler(handler))
      .build()
      .start()

/** Netty, with NIO or epoll, and the handler run on the event loop (Netty's
  * best case: the handler must not block) or offloaded to a virtual thread
  * (what serving a blocking handler takes).
  */
object NettyServer:
  import io.netty.bootstrap.ServerBootstrap
  import io.netty.buffer.{ByteBufUtil, Unpooled}
  import io.netty.channel.{ChannelFutureListener, ChannelHandlerContext, ChannelInitializer, ChannelOption, MultiThreadIoEventLoopGroup, SimpleChannelInboundHandler}
  import io.netty.channel.epoll.{EpollIoHandler, EpollServerSocketChannel}
  import io.netty.channel.nio.NioIoHandler
  import io.netty.channel.socket.SocketChannel
  import io.netty.channel.socket.nio.NioServerSocketChannel
  import io.netty.handler.codec.http.*

  def start(host: String, port: Int, epoll: Boolean, offload: Boolean): Unit =
    val group = MultiThreadIoEventLoopGroup(
      if epoll then EpollIoHandler.newFactory() else NioIoHandler.newFactory()
    )
    val executor = if offload then Executors.newVirtualThreadPerTaskExecutor() else null
    ServerBootstrap()
      .group(group)
      .channel(if epoll then classOf[EpollServerSocketChannel] else classOf[NioServerSocketChannel])
      .childOption(ChannelOption.TCP_NODELAY, java.lang.Boolean.TRUE)
      .childHandler(new ChannelInitializer[SocketChannel]:
        def initChannel(ch: SocketChannel): Unit =
          ch.pipeline()
            .addLast(HttpServerCodec())
            .addLast(HttpObjectAggregator(1024 * 1024))
            .addLast(Handler(executor))
      )
      .bind(host, port)
      .sync()

  private final class Handler(executor: java.util.concurrent.ExecutorService | Null)
      extends SimpleChannelInboundHandler[FullHttpRequest]:

    def channelRead0(ctx: ChannelHandlerContext, req: FullHttpRequest): Unit =
      // the request is released when this returns: copy what's needed
      val method = req.method.name
      val target = req.uri
      val body = ByteBufUtil.getBytes(req.content)
      val keepAlive = HttpUtil.isKeepAlive(req)
      if executor == null then reply(ctx, method, target, body, keepAlive)
      else executor.execute(() => reply(ctx, method, target, body, keepAlive))

    private def reply(ctx: ChannelHandlerContext, method: String, target: String, body: Array[Byte], keepAlive: Boolean): Unit =
      val r = respond(method, target, body)
      val res = DefaultFullHttpResponse(
        HttpVersion.HTTP_1_1, HttpResponseStatus.valueOf(r.status), Unpooled.wrappedBuffer(r.body)
      )
      res.headers
        .set(HttpHeaderNames.CONTENT_TYPE, r.contentType)
        .setInt(HttpHeaderNames.CONTENT_LENGTH, r.body.length)
      if keepAlive then ctx.writeAndFlush(res)
      else
        res.headers.set(HttpHeaderNames.CONNECTION, HttpHeaderValues.CLOSE)
        ctx.writeAndFlush(res).addListener(ChannelFutureListener.CLOSE)

    override def exceptionCaught(ctx: ChannelHandlerContext, cause: Throwable): Unit =
      ctx.close()
