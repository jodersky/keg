package keg.httpd

import scala.concurrent.duration.*

/** A minimum data rate, to cut off clients that send or receive too slowly
  * (e.g. slowloris attacks), while allowing long transfers.
  *
  * The rate is measured over the time spent waiting for the client: the
  * bytes transferred, divided by the time spent blocked in reads (or writes).
  * Time the application spends elsewhere, e.g. processing, doesn't count. The
  * first `grace` of waiting is free, to tolerate slow starts.
  *
  * @param bytesPerSecond the minimum rate. 0 means no minimum, see [[DataRate.Off]].
  */
case class DataRate(bytesPerSecond: Long, grace: FiniteDuration = 5.seconds):
  require(bytesPerSecond >= 0, "rate must not be negative")
  require(grace >= Duration.Zero, "grace period must not be negative")

object DataRate:
  /** No minimum rate. */
  val Off: DataRate = DataRate(0)

/** An incoming HTTP request. */
trait Request:

  /** The method, exactly as sent. Methods are case-sensitive. */
  def method(): String

  /** The raw request target, e.g. "/a%20b?x=1".
    *
    * Not decoded or normalized: parsing the path and query is up to the
    * application.
    */
  def target(): String

  /** "HTTP/1.1" or "HTTP/1.0". */
  def version(): String

  def headers(): Headers

  /** The protocol the client asks to switch to, if it does, e.g.
    * "websocket": in HTTP/1.1, the `upgrade` header of a request whose
    * `connection` header includes `upgrade`; in HTTP/2, the `:protocol` of a
    * CONNECT request (RFC 8441). See [[Response.tunnel]].
    */
  def upgradeProtocol(): Option[String]

  /** The client's address: a `java.net.InetSocketAddress` for TCP listeners,
    * a `java.net.UnixDomainSocketAddress` (usually without a path) for Unix
    * domain socket listeners.
    */
  def remoteAddress(): java.net.SocketAddress

  /** The TLS session, if the connection is secure. Gives access to client
    * certificates.
    */
  def tlsSession(): Option[javax.net.ssl.SSLSession]

  /** Open the request body. May be called only once.
    *
    * If the request declared `Expect: 100-continue`, `100 Continue` is sent at
    * this point (and only if the declared length is within `maxSize`). If the
    * handler never calls this, the client is never asked to send the body.
    *
    * The stream returns EOF at the end of the body. It throws an IOException
    * when a limit is broken or the body is malformed:
    *   - [[PayloadTooLargeException]] when more than `maxSize` bytes are read,
    *   - `java.net.SocketTimeoutException` when the deadline has passed, or
    *     the client sends slower than `minRate`,
    *   - [[MalformedRequestException]] for invalid chunked encoding.
    *
    * If one of these propagates out of the handler before the response is
    * committed, the server replies with 413, 408 or 400 respectively. In all
    * cases, the connection is closed afterwards.
    *
    * If the handler returns without reading the whole body, the server either
    * discards the rest (if it is known and small) or closes the connection.
    *
    * @param maxSize the maximum body size, in bytes. `null` uses the server's
    *   default.
    * @param timeout the deadline for reading the whole body, counted from now.
    *   Use Duration.Inf for no deadline. `null` uses the server's default.
    * @param minRate the minimum rate at which the client must send the body.
    *   Use DataRate.Off for no minimum. `null` uses the server's default.
    *
    * @throws PayloadTooLargeException immediately, without reading anything,
    *   if the declared content length exceeds `maxSize`
    * @throws IllegalStateException if called more than once
    */
  def body(
    maxSize: Long | Null = null,
    timeout: Duration | Null = null,
    minRate: DataRate | Null = null
  ): java.io.InputStream

  /** Trailers sent after a chunked body. Empty if there were none.
    *
    * Trailers are read with the body, under the limits passed to [[body]]
    * (and bounded in size like headers), so this method does no I/O.
    *
    * @throws IllegalStateException if the body has not been read to the end
    */
  def trailers(): Headers

/** A response body. See [[Response.body]].
  *
  * Besides the usual `write` methods, it can copy data from a source without
  * going through an intermediate array.
  */
trait BodyOutputStream extends java.io.OutputStream:

  /** Write everything `in` provides, until its end. `in` is read directly
    * into the response's buffer, saving the copy that `in.transferTo(this)`
    * would make. `in` is not closed.
    *
    * For responses without a body (HEAD, 204, 304), nothing is read.
    *
    * @return the number of bytes written
    * @throws java.io.IOException if a declared content length is exceeded,
    *   or as `write` does
    */
  def transferFrom(in: java.io.InputStream): Long

  /** Write `count` bytes of `file`, starting at `position`.
    *
    * Unless they fit in the response's buffer, the bytes are sent by the
    * operating system without passing through the JVM (sendfile).
    *
    * For responses without a body (HEAD, 204, 304), nothing is read.
    *
    * @throws java.io.EOFException if the file ends before `count` bytes
    * @throws java.io.IOException if a declared content length is exceeded,
    *   or as `write` does
    */
  def transferFrom(file: java.nio.channels.FileChannel, position: Long, count: Long): Unit

/** The request body exceeds the allowed size. */
class PayloadTooLargeException(val limit: Long)
    extends java.io.IOException(s"request body exceeds $limit bytes")

/** The request body is not valid (e.g. broken chunked encoding). */
class MalformedRequestException(message: String)
    extends java.io.IOException(message)

/** A read or write of the connection exceeded its timeout, or ran below its
  * minimum rate. A `SocketTimeoutException`, as documented for body streams;
  * the subclass tells the server's timeouts apart from those of the
  * application's own I/O (e.g. a call to another service), which are errors.
  */
class IoTimeoutException(message: String) extends java.net.SocketTimeoutException(message)

/** HTTP/2: the request's stream was reset, by the client (it cancelled the
  * request) or by the server (the client broke the protocol). Nothing more
  * can be read or sent; the server doesn't log it as an error.
  */
class StreamResetException(message: String) extends java.io.IOException(message)

/** The connection failed while the server was reading the request or writing
  * the response: the client closed it (e.g. a closed browser tab) or it was
  * reset. Nothing more can be read or sent; the server doesn't log it as an
  * error.
  */
class ConnectionClosedException(message: String, cause: Throwable | Null = null)
    extends java.io.IOException(message, cause)

/** Mutable interface for sending responses.
  *
  * A response is a state machine:
  *
  * ```
  * open --body()--> streaming --close()--> [sent]
  *   \--tunnel()--> [tunnel]
  * ```
  *
  * In the open state, the status, headers and other metadata may be set.
  * Calling [[body]] commits them, and the response is complete once the body
  * stream is closed.
  *
  * The server owns message framing: `content-length`, `transfer-encoding` and
  * `connection` cannot be set as headers. Use [[contentLength]] and
  * [[closeConnection]] instead. Depending on these, the body is sent with a
  * fixed length, chunked, or delimited by closing the connection (HTTP/1.0
  * clients).
  *
  * If the handler returns without closing the body stream, the response is
  * considered incomplete, which is an application bug. The server logs an
  * error and:
  *   - sends a 500 if nothing was sent yet,
  *   - otherwise aborts the connection without terminating the body, so that
  *     the client sees a truncated response.
  *
  * Closing or reusing the underlying connection is handled by the server once
  * the handler returns.
  */
trait Response:

  /** Set the HTTP status code and optional reason phrase. A standard reason
    * phrase is used if the message is empty. Defaults to 200.
    *
    * @throws IllegalStateException if not open
    * @throws IllegalArgumentException if the code is not in 200..599
    */
  def status(code: Int, message: String = ""): Unit

  /** Add an HTTP header. Names are lowercased. Calling it again with the same
    * name adds another value; it doesn't replace the first one.
    *
    * @throws IllegalStateException if not open
    * @throws IllegalArgumentException if the name is not a valid token, the
    *   value contains CR, LF or NUL, or the name is reserved by the server
    *   (content-length, transfer-encoding, connection)
    */
  def header(name: String, value: String): Unit

  /** Declare the exact length of the body.
    *
    * The body stream enforces it: writing past it throws an IOException, and
    * closing the stream before reaching it aborts the connection. Without a
    * declared length, the body is chunked (or delimited by closing the
    * connection for HTTP/1.0 clients).
    *
    * @throws IllegalStateException if not open
    */
  def contentLength(length: Long): Unit

  /** Close the connection after this response instead of reusing it.
    *
    * The server may also decide to close on its own, for example if the
    * request body wasn't fully read or the client asked for it.
    */
  def closeConnection(): Unit

  /** Set the deadline for writing the response, counted from now. Overrides
    * the server's default. Use Duration.Inf for no deadline.
    */
  def writeTimeout(timeout: Duration): Unit

  /** Set the minimum rate at which the client must receive the response,
    * counted from now. Overrides the server's default. Use DataRate.Off for no
    * minimum.
    *
    * A client that reads slower gets its connection closed, and writes to the
    * body throw a `java.net.SocketTimeoutException`.
    */
  def minWriteRate(rate: DataRate): Unit

  /** Commit status and headers, and get a stream for the body.
    *
    * The response is complete only once this stream is closed (see class
    * doc).
    *
    * If no content length was declared, the body is chunked (or delimited by
    * closing the connection, for HTTP/1.0 clients).
    *
    * The stream is buffered: nothing is sent until the buffer fills up, the
    * stream is flushed, or it is closed. Each send is one chunk, whatever the
    * size of the writes. Call `flush()` to send buffered data right away, e.g.
    * for server-sent events.
    *
    * For HEAD requests and 204/304 responses, the headers are sent as set
    * (including the content length) and any bytes written are discarded.
    *
    * @throws IllegalStateException if not open
    */
  def body(): BodyOutputStream

  /** Add a trailer, sent when the body stream is closed.
    *
    * It is up to the application to make sure that sending a trailer is
    * appropriate (e.g. by having sent a `trailer` header).
    *
    * @throws IllegalStateException if the body is not chunked (a content length
    *   was declared, or the client does not support chunked encoding) or has
    *   already been closed
    */
  def trailer(name: String, value: String): Unit

  /** Accept a protocol upgrade or a CONNECT request, and turn the
    * connection (HTTP/1.1) or the request's stream (HTTP/2) into a
    * bidirectional byte stream.
    *
    * The server picks the status: in HTTP/1.1, `101 Switching Protocols`
    * (with `connection: upgrade` and the requested `upgrade` header) for an
    * upgrade (see [[Request.upgradeProtocol]]), `200` for CONNECT; in HTTP/2,
    * where upgrades are CONNECT requests too (RFC 8441), `200`. Headers set so
    * far are sent too, e.g. `sec-websocket-accept`; any status set is ignored.
    * The head is sent right away.
    *
    * The tunnel lasts until the handler returns, after which the connection
    * is closed (HTTP/1.1), or the stream reset if it isn't closed both ways
    * (HTTP/2). Protocols such as websockets are built on top of it.
    *
    * @throws IllegalStateException if not open, if the request is neither an
    *   upgrade nor CONNECT, or if the request has a body that hasn't been
    *   read to the end
    */
  def tunnel(): Tunnel

/** A bidirectional byte stream over a connection, see [[Response.tunnel]].
  *
  * `in` and `out` may be used from different threads, but each one from one
  * thread at a time.
  */
trait Tunnel:

  /** Bytes from the client. Returns EOF when the client ends its side. */
  def in: java.io.InputStream

  /** Bytes to the client. Buffered: call `flush()` to send. Closing it ends
    * our side (half-close); the client can still send.
    */
  def out: java.io.OutputStream

  /** Bound each read from `in` by a timeout: a read that waits longer throws
    * a `java.net.SocketTimeoutException`, and the tunnel can't be read
    * anymore. Defaults to the server's idle timeout. Use Duration.Inf for no
    * timeout.
    */
  def readTimeout(timeout: Duration): Unit

  /** Bound each write (or flush) to `out` by a timeout. A write that takes
    * longer throws a `java.net.SocketTimeoutException`, and the connection is
    * closed (HTTP/1.1) or the stream reset (HTTP/2). Defaults to the server's write timeout. Use Duration.Inf for no
    * timeout.
    */
  def writeTimeout(timeout: Duration): Unit

  /** Close the connection (HTTP/1.1) or reset the stream (HTTP/2) right
    * away, e.g. when the peer misbehaves or stops responding. Blocked reads
    * and writes fail. May be called from any thread.
    */
  def abort(): Unit

  /** Call `f` once when the server stops gracefully, or right away if it is
    * stopping already. Lets the protocol on top end properly (e.g. a
    * websocket close) before the server is killed.
    *
    * `f` runs on the thread that stops the server (or calls this method), so
    * it must not block for long. Exceptions it throws are logged.
    */
  def onShutdown(f: () => Unit): Unit
