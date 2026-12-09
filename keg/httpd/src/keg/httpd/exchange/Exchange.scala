package keg.httpd
package exchange

import java.io.IOException
import java.lang.System.Logger.Level
import java.nio.channels.FileChannel
import scala.concurrent.duration.Duration
import scala.util.control.NonFatal

// How a protocol (HTTP/1.1, HTTP/2) plugs into the protocol-independent
// exchange, [[ServerRequest]] and [[ServerResponse]]. Those check what the
// application does; these only frame and move bytes.

/** The status line and headers of a response, as decided by the application
  * (plus a date).
  *
  * @param status 0 for a tunnel: the protocol chooses
  * @param reason the application's reason phrase, or empty
  */
private[httpd] final class ResponseHead(val status: Int, val reason: String, val headers: Headers)

/** The wire side of one response. */
private[httpd] trait ResponseSink:

  /** Whether any of the response has reached the client. May be called from
    * any thread.
    */
  def headSent: Boolean

  /** Send `100 Continue`, unless the head has been sent (checked atomically
    * with sending). May be called from another thread than the one writing
    * the response.
    */
  def sendContinue(): Unit

  /** Start the response. The protocol may keep the head buffered until the
    * first body data is sent.
    *
    * @param length the declared length, or -1
    * @param bodyAllowed whether the response has a body: no data is written
    *   otherwise (HEAD, 204, 304)
    * @param close whether the connection should be closed afterwards
    */
  def open(head: ResponseHead, length: Long, bodyAllowed: Boolean, close: Boolean): BodySink

  /** Whether the response can carry trailers. Called after [[open]]. */
  def trailersAllowed: Boolean

  /** Drop what has been buffered of the response. Only before [[headSent]]. */
  def discard(): Unit

  /** Send the head of a successful upgrade or CONNECT, ending the exchange's
    * HTTP framing. The tunnel itself is opened by `t`.
    */
  def tunnel(t: ServerResponse.TunnelSupport, head: ResponseHead): Unit

  /** Whether the connection can be reused once the response is complete. */
  def keepAlive: Boolean

/** The wire side of a response body. Lengths are checked by the caller;
  * IOExceptions break the response.
  */
private[httpd] trait BodySink:
  def write(b: Array[Byte], off: Int, len: Int): Unit

  /** Copy `in` until its end or `max` bytes.
    *
    * @return the number of bytes copied
    */
  def transferFrom(in: java.io.InputStream, max: Long): Long

  def transferFile(file: FileChannel, position: Long, count: Long): Unit
  def flush(): Unit

  /** End the body, with trailers or null. */
  def close(trailers: Headers | Null): Unit

/** The wire side of a request body. */
private[httpd] trait RequestSource:

  /** The declared length, or -1 if unknown. 0 if there is no body. */
  def length: Long

  /** Whether the client waits for `100 Continue` before sending the body. */
  def expectContinue: Boolean

  /** Bound reads of the body. */
  def limits(timeout: Duration, minRate: DataRate): Unit

  /** Open the body; called at most once. */
  def open(maxSize: Long): BodyInputStream

  /** Called once the handler has returned: dispose of the unread body, if
    * any. Discards up to `maxDrain` bytes before `deadline` where the protocol
    * needs to.
    *
    * @param stream the body, if it was opened
    * @return whether the connection can be reused
    */
  def finish(stream: BodyInputStream | Null, maxDrain: Long, deadline: Long): Boolean

private[httpd] object Exchange:

  /** Run the handler for one exchange. If it fails, answer with an error if
    * the response can still be replaced; otherwise, complain if it left the
    * response incomplete.
    *
    * @return whether the handler returned normally
    */
  def run(
    handler: (Request, Response) => Unit,
    req: ServerRequest,
    res: ServerResponse,
    method: String,
    target: String
  ): Boolean =
    try handler(req, res)
    catch
      case e @ (_: StreamResetException | _: ConnectionClosedException) =>
        // the client is gone: nothing to answer, and not a server error
        log.log(Level.DEBUG, s"$method $target: ${e.getMessage}")
        return false
      case e if NonFatal(e) || e.isInstanceOf[StackOverflowError] =>
        val status = e match
          case _: PayloadTooLargeException => 413
          case _: MalformedRequestException => 400
          // the server's own timeouts, not the handler's (write timeouts have
          // closed the socket)
          case _: IoTimeoutException => 408
          case _ =>
            log.log(Level.ERROR, s"error handling $method $target", e)
            500
        // the client's fault, and any client can cause it: not an error, but
        // useful to tell why a client got it
        if status != 500 then log.log(Level.DEBUG, s"$method $target: $status, ${e.getMessage}")
        if !res.headSent then
          try res.sendError(status)
          catch case _: IOException => ()
        return false
    if !res.complete then
      log.log(Level.ERROR, s"handler for $method $target returned without closing the response body")
    true
