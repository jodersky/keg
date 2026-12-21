package keg.httpd
package transport

import java.io.{EOFException, IOException}
import java.lang.System.Logger.Level
import java.net.{SocketAddress, SocketTimeoutException}
import scala.concurrent.duration.*
import scala.util.control.NonFatal
import keg.httpd.http1.Http1Connection
import keg.httpd.http2.{Http2, Http2Connection}
import keg.httpd.io.*

/** One client connection, served on its own (virtual) thread: the TLS
  * handshake (bounded by `headerTimeout`), then HTTP/1.x or HTTP/2, see
  * [[Http1Connection]] and [[Http2Connection]].
  */
private[httpd] final class Connection(
  socket: StreamSocket,
  tls: Option[Tls.Context],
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
  @volatile private var h2: Http2Connection | Null = null

  // A read timeout only shuts down input, so that 408 can still be sent. A
  // write timeout closes the connection.
  private val readGuard = IoGuard("read", () => shutdownInput())
  private val writeGuard = IoGuard("write", () => close())
  private val headerTimeoutNanos = config.headerTimeout.toNanos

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
    val in = BufferedInput(io, readGuard, bufferSize = if tls.isDefined then 17 * 1024 else BufferedInput.DefaultSize)
    val out = ConnectionOutput(io, writeGuard)

    val http2 =
      if alpn == "h2" then
        // the client starts with the preface
        val ok = expect(in, Http2.Preface)
        if !ok then
          try
            out.write(Http2.goAwayFrame(keg.httpd.http2.ErrorCode.ProtocolError))
            out.flush()
          catch case _: IOException => ()
        ok
      else
        val h1 = Http1Connection(
          in, out, writeGuard, handler, config, remote, session, stopping,
          idle = b => this.idle = b,
          shutdownOutput = () =>
            try io.shutdownOutput()
            catch case _: IOException => (),
          close = () => close(),
          register = register
        )
        h1.run() && expect(in, Http2.PrefaceRest)
    if http2 then
      val c = Http2Connection(
        in, out, readGuard, writeGuard, handler, config, watchdog, remote, session,
        () => shutdownInput()
      )
      h2 = c
      if stopping() then c.shutdown() // stop() may have missed it
      c.run()

  /** Read `bytes`, within `headerTimeout`. @return whether they came */
  private def expect(in: BufferedInput, bytes: Array[Byte]): Boolean =
    in.setDeadline(System.nanoTime() + headerTimeoutNanos)
    val b = new Array[Byte](bytes.length)
    var n = 0
    try
      while n < b.length do
        val r = in.read(b, n, b.length - n)
        if r < 0 then return false
        n += r
    catch case _: SocketTimeoutException => return false
    java.util.Arrays.equals(b, bytes)

private[httpd] object Connection:
  /** How long sending close_notify may take. */
  val CloseNotifyTimeout: FiniteDuration = 1.second
