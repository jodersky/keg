package keg.httpd
package http1

import java.io.{EOFException, IOException}
import java.lang.System.Logger.Level
import java.net.{SocketAddress, SocketTimeoutException}
import javax.net.ssl.SSLSession
import keg.httpd.exchange.{Exchange, ServerRequest, ServerResponse}
import keg.httpd.io.{BufferedInput, ConnectionOutput, IoGuard}
import scala.concurrent.duration.*

/** HTTP/1.x on a connection: requests are read and handled one after
  * another, on the connection's thread.
  *
  * Each phase is bounded:
  *   - waiting for a request: `idleTimeout`
  *   - reading the request line and headers: `headerTimeout` (a deadline)
  *   - reading the body: chosen by the handler, see [[Request.body]]
  *   - writing the response: chosen by the handler, see
  *     [[Response.writeTimeout]]
  *   - discarding an unread body: `drainTimeout`
  *   - tunnels: per read and write, see [[Tunnel]]
  *
  * @param writeGuard the guard of `out`
  * @param idle called with true while waiting for a request, when stopping
  *   the server may end the connection, and with false once one arrives
  * @param shutdownOutput half-closes the connection, for tunnels and
  *   lingering closes
  * @param close closes the connection
  * @param register registers a shutdown hook of a tunnel with the connection
  */
private[httpd] final class Http1Connection(
  in: BufferedInput,
  out: ConnectionOutput,
  writeGuard: IoGuard,
  handler: (Request, Response) => Unit,
  config: ServerConfig,
  remote: SocketAddress,
  session: Option[SSLSession],
  stopping: () => Boolean,
  idle: Boolean => Unit,
  shutdownOutput: () => Unit,
  close: () => Unit,
  register: (() => Unit) => Unit
):
  private val headerTimeoutNanos = config.headerTimeout.toNanos
  private val idleTimeoutMillis = math.min(config.idleTimeout.toMillis, Int.MaxValue).toInt
  private val parser = HeadParser(config.maxRequestLineSize, config.maxHeaderSize, config.maxHeaderCount)

  /** Serve requests until the connection ends.
    *
    * @return true if the client started with HTTP/2's preface (prior
    *   knowledge, RFC 9113 §3.3): the connection goes on with HTTP/2, after
    *   the rest of the preface (`SM\r\n\r\n`)
    */
  def run(): Boolean =
    var keepAlive = true
    var first = true
    while keepAlive do
      // wait for the next request
      writeGuard.clearDeadline()
      writeGuard.setMinRate(DataRate.Off)
      in.setMinRate(DataRate.Off)
      in.setIdleTimeout(idleTimeoutMillis)
      idle(true)
      if stopping() then return false
      val ready =
        try in.await()
        catch case _: SocketTimeoutException => false
      idle(false)
      if !ready || stopping() then return false

      // read the head
      in.setDeadline(System.nanoTime() + headerTimeoutNanos)
      val head =
        try parser.parseRequest(in)
        catch
          case e: RequestHeadException =>
            log.log(Level.DEBUG, s"rejected request from $remote: ${e.getMessage}")
            reject(e.status)
            return false
          case _: SocketTimeoutException =>
            reject(408)
            return false
          case _: EOFException => return false
      if head == null then return false

      if head.isHttp2Preface then
        // only as the connection's start
        if config.http2.enabled && first then return true
        reject(505)
        return false
      first = false

      keepAlive = exchange(head)
    false

  /** Respond to a request that couldn't be parsed. Best effort. */
  private def reject(status: Int): Unit =
    try
      Http1Sink.response(out, writeGuard, false, true, false, config.writeTimeout).sendError(status)
    catch case _: IOException => ()

  /** Handle one request.
    *
    * @return whether the connection can be reused
    */
  private def exchange(head: RequestHead): Boolean =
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
        shutdownOutput,
        close,
        register
      )
    val res = Http1Sink.response(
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
    req = Http1Source.request(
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

    val reusable =
      Exchange.run(handler, req.nn, res, head.method, head.target) &&
        res.finish() &&
        req.nn.finish(config.maxDrainSize, System.nanoTime() + config.drainTimeout.toNanos)
    if !reusable && res.complete && !req.nn.bodyConsumed then linger()
    reusable

  /** After a response sent before the request's body was read (a body too
    * large, an error of the handler, ...), half-close the connection and
    * read and drop what the client still sends, for a while: closing with
    * unread data makes TCP reset the connection, and the client may lose the
    * response (RFC 9112 §9.6).
    */
  private def linger(): Unit =
    // TLS sends close_notify: a write, which blocks if the client doesn't read
    writeGuard.setMinRate(DataRate.Off)
    writeGuard.setDeadline(System.nanoTime() + Http1Connection.LingerTime.toNanos)
    try writeGuard.guard(0)(shutdownOutput())
    catch case _: IOException => return
    in.setMinRate(DataRate.Off)
    in.setDeadline(System.nanoTime() + Http1Connection.LingerTime.toNanos)
    val scratch = new Array[Byte](16 * 1024)
    var left = Http1Connection.LingerBytes
    try
      while left > 0 do
        val n = in.read(scratch, 0, scratch.length)
        if n < 0 then return
        left -= n
    catch case _: IOException => ()

private[httpd] object Http1Connection:
  /** How long [[Http1Connection.linger]] reads, at most. */
  val LingerTime: FiniteDuration = 1.second
  /** How much it reads, at most. */
  val LingerBytes: Long = 1024 * 1024
