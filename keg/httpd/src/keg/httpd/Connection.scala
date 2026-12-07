package keg.httpd

import java.io.{EOFException, IOException}
import java.lang.System.Logger.Level
import java.net.{SocketAddress, SocketTimeoutException, StandardSocketOptions}
import java.nio.channels.SocketChannel
import scala.util.control.NonFatal

/** One client connection, served on its own (virtual) thread.
  *
  * Requests are read and handled one after another. Each phase is bounded:
  *   - waiting for a request: `idleTimeout`
  *   - reading the request line and headers: `headerTimeout` (a deadline)
  *   - reading the body: chosen by the handler, see [[Request.body]]
  *   - writing the response: chosen by the handler, see
  *     [[Response.writeTimeout]]
  *   - discarding an unread body: `drainTimeout`
  */
private[httpd] final class Connection(
  channel: SocketChannel,
  handler: (Request, Response) => Unit,
  config: ServerConfig,
  watchdog: Watchdog,
  stopping: () => Boolean
):
  import Connection.*

  @volatile private var idle = false
  @volatile private var thread: Thread | Null = null

  // A read timeout only shuts down input, so that 408 can still be sent. A
  // write timeout closes the connection.
  private val readGuard = IoGuard("read", () => shutdownInput())
  private val writeGuard = IoGuard("write", () => close())
  private val headerTimeoutNanos = config.headerTimeout.toNanos
  private val idleTimeoutMillis = math.min(config.idleTimeout.toMillis, Int.MaxValue).toInt

  /** Close the connection if it is waiting for a request. Returns whether it
    * was idle.
    */
  def closeIfIdle(): Boolean =
    if idle then
      close()
      true
    else false

  /** Close the connection and interrupt its thread. */
  def kill(): Unit =
    close()
    val t = thread
    if t != null then t.interrupt()

  private def shutdownInput(): Unit =
    try channel.shutdownInput()
    catch case _: IOException => close()

  private def close(): Unit =
    try channel.close()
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
      watchdog.unregister(readGuard)
      watchdog.unregister(writeGuard)
      close()

  private def serve(): Unit =
    if channel.supportedOptions.contains(StandardSocketOptions.TCP_NODELAY) then
      channel.setOption(StandardSocketOptions.TCP_NODELAY, java.lang.Boolean.TRUE)
    val remote = channel.getRemoteAddress
    val in = BufferedInput(channel, readGuard)
    val out = ConnectionOutput(channel, writeGuard)
    val parser = HeadParser(config.maxRequestLineSize, config.maxHeaderSize, config.maxHeaderCount)

    /** Respond to a request that couldn't be parsed. Best effort. */
    def reject(status: Int): Unit =
      try
        ServerResponse(out, writeGuard, false, true, false, config.writeTimeout).sendError(status)
      catch case _: IOException => ()

    var keepAlive = true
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

      keepAlive = exchange(head, in, out, parser, remote)

  /** Handle one request.
    *
    * @return whether the connection can be reused
    */
  private def exchange(
    head: RequestHead,
    in: BufferedInput,
    out: ConnectionOutput,
    parser: HeadParser,
    remote: SocketAddress
  ): Boolean =
    val res = ServerResponse(
      out,
      writeGuard,
      isHead = head.method == "HEAD",
      http11 = head.version == "HTTP/1.1",
      requestKeepAlive = head.keepAlive,
      defaultWriteTimeout = config.writeTimeout,
      defaultMinWriteRate = config.minWriteRate,
      closing = stopping
    )
    val req = ServerRequest(
      head,
      in,
      parser,
      config.maxBodySize,
      config.bodyTimeout,
      config.minBodyRate,
      remote,
      None,
      () => res.sendContinue()
    )

    try handler(req, res)
    catch
      case NonFatal(e) =>
        val status = e match
          case _: PayloadTooLargeException => 413
          case _: MalformedRequestException => 400
          case _: SocketTimeoutException => 408 // (write timeouts have closed the channel)
          case _ =>
            log.log(Level.ERROR, s"error handling ${head.method} ${head.target}", e)
            500
        if !res.headSent then
          try res.sendError(status)
          catch case _: IOException => ()
        return false

    if !res.complete then
      log.log(
        Level.ERROR,
        s"handler for ${head.method} ${head.target} returned without closing the response body"
      )
    res.finish() && req.finish(config.maxDrainSize, System.nanoTime() + config.drainTimeout.toNanos)

private[httpd] object Connection:
  val log: System.Logger = System.getLogger("keg.httpd")
