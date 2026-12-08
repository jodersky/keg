package keg.httpd.websocket

import keg.httpd.{Request, Response}
import java.nio.charset.StandardCharsets.{ISO_8859_1, US_ASCII}
import java.util.Base64
import scala.concurrent.duration.*
import scala.util.control.NonFatal

/** Websockets (RFC 6455), built on [[Response.tunnel]].
  *
  * {{{
  * if WebSocket.isRequest(req) then
  *   WebSocket.accept(req, res): ws =>
  *     var done = false
  *     while !done do
  *       ws.receive() match
  *         case WsMessage.Text(t) => ws.send(t)
  *         case WsMessage.Shutdown => ws.close(1001, "going away")
  *         case WsMessage.Closed(_, _) => done = true
  *         case _ =>
  * }}}
  *
  * Extensions (e.g. permessage-deflate) are not supported.
  */
object WebSocket:

  /** Whether the request asks for a websocket: in HTTP/1.1, a GET upgrading
    * to "websocket", with a `sec-websocket-key`; in HTTP/2, a CONNECT with
    * `:protocol` "websocket" (RFC 8441). (Version mismatches are handled by
    * [[accept]].)
    */
  def isRequest(req: Request): Boolean =
    if isHttp2(req) then req.method() == "CONNECT" && req.upgradeProtocol().contains("websocket")
    else
      req.method() == "GET" &&
        req.upgradeProtocol().exists(listContains(_, "websocket")) &&
        req.headers().get("sec-websocket-key").isDefined

  private def isHttp2(req: Request): Boolean = req.version() == "HTTP/2"

  /** The subprotocols the client offers, in order of preference. */
  def requestedProtocols(req: Request): Seq[String] =
    req.headers().getAll("sec-websocket-protocol").flatMap(splitList).toSeq

  /** Accept a websocket, run `handler`, and return once the session is over.
    *
    * If the request is not a valid websocket request, responds with 400 (or
    * 426 for an unsupported version) and returns without running `handler`.
    *
    * When `handler` returns, the session is closed if it isn't already: with
    * code 1000 (1001 if the server is shutting down, 1011 if `handler`
    * threw). The closing handshake is awaited for up to
    * `options.closeTimeout`, then the connection is closed.
    *
    * Headers set on `res` before are sent with the handshake response.
    *
    * @param subprotocol the subprotocol to use, one of
    *   [[requestedProtocols]]
    */
  def accept(
    req: Request,
    res: Response,
    options: WsOptions = WsOptions(),
    subprotocol: Option[String] = None
  )(handler: WsSession => Unit): Unit =
    // HTTP/2 has no key: the CONNECT's 200 is the handshake (RFC 8441 §5)
    val key = req.headers().get("sec-websocket-key")
    if !isRequest(req) || !(isHttp2(req) || key.exists(validKey)) then
      reject(res, 400)
      return
    if !req.headers().get("sec-websocket-version").contains("13") then
      res.header("sec-websocket-version", "13")
      reject(res, 426)
      return
    subprotocol.foreach: p =>
      require(requestedProtocols(req).contains(p), s"subprotocol '$p' was not requested")
      res.header("sec-websocket-protocol", p)
    if !isHttp2(req) then res.header("sec-websocket-accept", acceptKey(key.get))

    val tunnel = res.tunnel()
    val session = Session(tunnel, options, subprotocol)
    tunnel.onShutdown(() => session.signalShutdown())
    session.start()
    var code = 1000
    try handler(session)
    catch
      case e: Throwable =>
        code = 1011
        throw e
    finally session.finish(if code == 1000 && session.shuttingDown then 1001 else code)

  private def reject(res: Response, status: Int): Unit =
    res.status(status)
    res.contentLength(0)
    res.closeConnection()
    res.body().close()

  /** The `sec-websocket-accept` value for a key (RFC 6455 §4.2.2). */
  def acceptKey(key: String): String =
    val input = (key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(US_ASCII)
    Base64.getEncoder.encodeToString(Sha1(input))

  /** A key is the base64 encoding of 16 bytes. */
  private def validKey(key: String): Boolean =
    try Base64.getDecoder.decode(key.getBytes(ISO_8859_1)).length == 16
    catch case NonFatal(_) => false

  private def splitList(value: String): Seq[String] =
    value.split(',').iterator.map(_.trim).filter(_.nonEmpty).toSeq

  private def listContains(value: String, token: String): Boolean =
    splitList(value).exists(_.equalsIgnoreCase(token))

/** A websocket session, see [[WebSocket.accept]].
  *
  * Pings from the client are answered, and the client is pinged when it is
  * silent (see [[WsOptions]]). Received messages are queued until consumed
  * with [[receive]]. When the queue is full, the client is no longer read,
  * which slows it down.
  */
trait WsSession:

  /** The next message. Blocks until there is one.
    *
    * Returns [[WsMessage.Shutdown]] once if the server is stopping, ahead of
    * queued messages, and [[WsMessage.Closed]] once the session is over
    * (and from then on). May be called by one thread at a time.
    */
  def receive(): WsMessage

  /** Send a text message. Thread-safe.
    *
    * @throws java.io.IOException if the session is closed, or on failure
    */
  def send(text: String): Unit

  /** Send a binary message. Thread-safe.
    *
    * @throws java.io.IOException if the session is closed, or on failure
    */
  def send(data: Array[Byte]): Unit

  /** Start the closing handshake: no more messages can be sent, and
    * [[receive]] returns [[WsMessage.Closed]] once the client has answered
    * (or after `closeTimeout`). Does nothing if already closing.
    *
    * @param code a status code (RFC 6455 §7.4): 1000-1003, 1007-1014 or
    *   3000-4999
    * @param reason at most 123 bytes of UTF-8
    */
  def close(code: Int = 1000, reason: String = ""): Unit

  /** Drop the connection without a closing handshake. [[receive]] then
    * returns `Closed(1006, "aborted")`. Thread-safe, never blocks.
    */
  def abort(): Unit

  /** Wait until the session is over, without consuming messages, and return
    * how it ended (the same as the [[WsMessage.Closed]] that [[receive]]
    * returns). Thread-safe.
    */
  def awaitClose(): WsMessage.Closed

  /** Like `awaitClose()`, but gives up after `timeout`.
    *
    * @return None if the session wasn't over in time
    */
  def awaitClose(timeout: FiniteDuration): Option[WsMessage.Closed]

  /** Whether the server is stopping, see [[WsMessage.Shutdown]]. */
  def shuttingDown: Boolean

  /** The subprotocol in use, if any. */
  def subprotocol: Option[String]

enum WsMessage:
  case Text(value: String)
  case Binary(value: Array[Byte])

  /** The server is stopping. The session is still open: the application
    * decides how to end it, e.g. by sending a last message and closing with
    * 1001 (going away) or 1012 (service restart).
    */
  case Shutdown

  /** The session is over.
    *
    * @param code the client's status code, 1005 if it sent none, or 1006 if
    *   the connection ended without a closing handshake
    */
  case Closed(code: Int, reason: String)

/** @param maxMessageSize larger messages close the session with 1009
  * @param queueSize received messages not yet consumed by `receive()`
  * @param pingInterval the client is pinged after this much silence
  * @param pingTimeout without any data from the client for this long, the
  *   connection is closed
  * @param closeTimeout how long to wait for the client to answer a close
  */
case class WsOptions(
  maxMessageSize: Int = 1024 * 1024,
  queueSize: Int = 16,
  pingInterval: FiniteDuration = 30.seconds,
  pingTimeout: FiniteDuration = 75.seconds,
  closeTimeout: FiniteDuration = 10.seconds
):
  require(maxMessageSize >= 0 && queueSize > 0)
  require(pingInterval > Duration.Zero && pingTimeout > Duration.Zero && closeTimeout > Duration.Zero)
