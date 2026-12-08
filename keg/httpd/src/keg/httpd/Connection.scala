package keg.httpd

import java.io.{EOFException, IOException}
import java.lang.System.Logger.Level
import java.net.{SocketAddress, SocketTimeoutException}
import scala.concurrent.duration.*
import scala.util.control.NonFatal

/** One client connection, served on its own (virtual) thread.
  *
  * Requests are read and handled one after another. Each phase is bounded:
  *   - the TLS handshake: `headerTimeout` (a deadline)
  *   - waiting for a request: `idleTimeout`
  *   - reading the request line and headers: `headerTimeout` (a deadline)
  *   - reading the body: chosen by the handler, see [[Request.body]]
  *   - writing the response: chosen by the handler, see
  *     [[Response.writeTimeout]]
  *   - discarding an unread body: `drainTimeout`
  *   - tunnels: per read and write, see [[Tunnel]]
  */
private[httpd] final class Connection(
  socket: StreamSocket,
  tls: Option[Tls],
  handler: (Request, Response) => Unit,
  config: ServerConfig,
  watchdog: Watchdog,
  stopping: () => Boolean
):
  import Connection.*

  @volatile private var idle = false
  // the socket requests and responses go through: `socket`, or TLS over it
  @volatile private var io: StreamSocket = socket
  @volatile private var thread: Thread | Null = null
  @volatile private var h2: http2.Http2Connection | Null = null

  // A read timeout only shuts down input, so that 408 can still be sent. A
  // write timeout closes the connection.
  private val readGuard = IoGuard("read", () => shutdownInput())
  private val writeGuard = IoGuard("write", () => close())
  private val headerTimeoutNanos = config.headerTimeout.toNanos
  private val idleTimeoutMillis = math.min(config.idleTimeout.toMillis, Int.MaxValue).toInt

  // shutdown hooks of a tunnel, see Tunnel.onShutdown
  private var hooks = List.empty[() => Unit]
  private var shutDown = false

  /** Called when the server stops gracefully: end the connection if it is
    * waiting for a request, and run the shutdown hooks of a tunnel.
    */
  def shutdown(): Unit =
    val c = h2
    if c != null then c.shutdown()
    // the connection's thread then ends it, as after an idle timeout
    else if idle then shutdownInput()
    val hs = synchronized:
      shutDown = true
      val hs = hooks
      hooks = Nil
      hs
    hs.reverse.foreach(runHook)

  private def register(f: () => Unit): Unit =
    val now = synchronized:
      if !shutDown && !stopping() then hooks ::= f
      shutDown || stopping()
    if now then runHook(f)

  private def runHook(f: () => Unit): Unit =
    try f()
    catch case NonFatal(e) => log.log(Level.ERROR, "error in a tunnel's shutdown hook", e)

  /** Close the connection and interrupt its thread. */
  def kill(): Unit =
    close()
    val c = h2
    if c != null then c.kill()
    val t = thread
    if t != null then t.interrupt()

  private def shutdownInput(): Unit =
    try io.shutdownInput()
    catch case _: IOException => close()

  private def close(): Unit =
    try socket.close()
    catch case _: IOException => ()

  def run(): Unit =
    thread = Thread.currentThread()
    watchdog.register(readGuard)
    watchdog.register(writeGuard)
    try serve()
    catch
      case e: IOException => log.log(Level.DEBUG, "connection error", e)
      case _: InterruptedException => () // killed
    finally
      if io ne socket then closeTls()
      watchdog.unregister(readGuard)
      watchdog.unregister(writeGuard)
      close()

  /** Send TLS's close_notify, so that the client can tell the end of the
    * connection from a truncation by an attacker (it matters for responses
    * whose body ends with the connection). Best effort, and bounded: the
    * client may not read.
    */
  private def closeTls(): Unit =
    writeGuard.setMinRate(DataRate.Off)
    writeGuard.setDeadline(System.nanoTime() + CloseNotifyTimeout.toNanos)
    try writeGuard.guard(0)(io.shutdownOutput())
    catch case _: IOException => ()

  private def serve(): Unit =
    val remote = socket.remoteAddress
    val (tlsIo, session, alpn) = tls match
      case None => (socket, None, "")
      case Some(t) =>
        // the write guard closes the connection when it expires, which also
        // ends a blocked read
        writeGuard.setDeadline(System.nanoTime() + headerTimeoutNanos)
        try writeGuard.guard(0)(Platform.startTls(socket, t, config.http2.enabled))
        catch
          case e: IOException =>
            log.log(Level.DEBUG, s"TLS handshake with $remote failed", e)
            return
        finally writeGuard.clearDeadline()
    io = tlsIo
    // TLS: room for a whole record, which is then decrypted in place
    val in = BufferedInput(io, readGuard, bufferSize = if tls.isDefined then 17 * 1024 else 8192)
    val out = ConnectionOutput(io, writeGuard)
    val parser = HeadParser(config.maxRequestLineSize, config.maxHeaderSize, config.maxHeaderCount)

    if alpn == "h2" then
      // the client starts with the preface right away
      in.setDeadline(System.nanoTime() + headerTimeoutNanos)
      val preface = new Array[Byte](http2.Http2.Preface.length)
      var n = 0
      try
        while n < preface.length do
          val r = in.read(preface, n, preface.length - n)
          if r < 0 then return
          n += r
      catch case _: SocketTimeoutException => return
      if !java.util.Arrays.equals(preface, http2.Http2.Preface) then return
      return serveHttp2(in, out, remote, session)

    /** Respond to a request that couldn't be parsed. Best effort. */
    def reject(status: Int): Unit =
      try
        ServerResponse(out, writeGuard, false, true, false, config.writeTimeout).sendError(status)
      catch case _: IOException => ()

    var keepAlive = true
    var first = true
    while keepAlive do
      // wait for the next request
      writeGuard.clearDeadline()
      writeGuard.setMinRate(DataRate.Off)
      in.setMinRate(DataRate.Off)
      in.setIdleTimeout(idleTimeoutMillis)
      idle = true
      if stopping() then return
      val ready =
        try in.await()
        catch case _: SocketTimeoutException => false
      idle = false
      if !ready || stopping() then return

      // read the head
      in.setDeadline(System.nanoTime() + headerTimeoutNanos)
      val head =
        try parser.parseRequest(in)
        catch
          case e: RequestHeadException =>
            log.log(Level.DEBUG, s"rejected request from $remote: ${e.getMessage}")
            reject(e.status)
            return
          case _: SocketTimeoutException =>
            reject(408)
            return
          case _: EOFException => return
      if head == null then return

      if head.isHttp2Preface then
        // prior knowledge (RFC 9113 §3.3), only as the connection's start
        if !config.http2.enabled || !first then
          reject(505)
          return
        val rest = new Array[Byte](http2.Http2.PrefaceRest.length)
        var n = 0
        try
          while n < rest.length do
            val r = in.read(rest, n, rest.length - n)
            if r < 0 then return
            n += r
        catch case _: SocketTimeoutException => return
        if !java.util.Arrays.equals(rest, http2.Http2.PrefaceRest) then return
        return serveHttp2(in, out, remote, session)
      first = false

      keepAlive = exchange(head, in, out, parser, remote, session)

  private def serveHttp2(
    in: BufferedInput,
    out: ConnectionOutput,
    remote: SocketAddress,
    session: Option[javax.net.ssl.SSLSession]
  ): Unit =
    val c = http2.Http2Connection(
      in, out, readGuard, writeGuard, handler, config, watchdog, remote, session,
      () => shutdownInput()
    )
    h2 = c
    if stopping() then c.shutdown() // stop() may have missed it
    c.run()

  /** Handle one request.
    *
    * @return whether the connection can be reused
    */
  private def exchange(
    head: RequestHead,
    in: BufferedInput,
    out: ConnectionOutput,
    parser: HeadParser,
    remote: SocketAddress,
    session: Option[javax.net.ssl.SSLSession]
  ): Boolean =
    var req: ServerRequest | Null = null
    val tunnels = new ServerResponse.TunnelSupport:
      def isConnect = head.method == "CONNECT"
      def upgrade = head.upgrade
      def requestConsumed = req.nn.bodyConsumed
      def open() = ServerTunnel(
        in,
        out,
        writeGuard,
        config.idleTimeout,
        config.writeTimeout,
        () =>
          try io.shutdownOutput()
          catch case _: IOException => (),
        () => close(),
        register
      )
    val res = ServerResponse(
      out,
      writeGuard,
      isHead = head.method == "HEAD",
      http11 = head.version == "HTTP/1.1",
      requestKeepAlive = head.keepAlive,
      defaultWriteTimeout = config.writeTimeout,
      defaultMinWriteRate = config.minWriteRate,
      closing = stopping,
      tunnels = tunnels
    )
    req = ServerRequest(
      head,
      in,
      parser,
      config.maxBodySize,
      config.bodyTimeout,
      config.minBodyRate,
      remote,
      session,
      () => res.sendContinue()
    )

    if !handle(handler, req.nn, res, head.method, head.target) then return false
    res.finish() && req.nn.finish(config.maxDrainSize, System.nanoTime() + config.drainTimeout.toNanos)

private[httpd] object Connection:
  val log: System.Logger = System.getLogger("keg.httpd")

  /** Run the handler for one exchange. If it fails, answer with an error if
    * the response can still be replaced; otherwise, complain if it left the
    * response incomplete.
    *
    * @return whether the handler returned normally
    */
  def handle(
    handler: (Request, Response) => Unit,
    req: ServerRequest,
    res: ServerResponse,
    method: String,
    target: String
  ): Boolean =
    try handler(req, res)
    catch
      case e: StreamResetException =>
        log.log(Level.DEBUG, s"$method $target: ${e.getMessage}")
        return false
      case NonFatal(e) =>
        val status = e match
          case _: PayloadTooLargeException => 413
          case _: MalformedRequestException => 400
          case _: SocketTimeoutException => 408 // (write timeouts have closed the socket)
          case _ =>
            log.log(Level.ERROR, s"error handling $method $target", e)
            500
        if !res.headSent then
          try res.sendError(status)
          catch case _: IOException => ()
        return false
    if !res.complete then
      log.log(Level.ERROR, s"handler for $method $target returned without closing the response body")
    true

  /** How long sending close_notify may take. */
  val CloseNotifyTimeout: FiniteDuration = 1.second
