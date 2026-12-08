package keg.httpd
package http1

import java.io.{IOException, InputStream, OutputStream}
import scala.concurrent.duration.*
import keg.httpd.io.{BufferedInput, ConnectionOutput, IoGuard}

/** The server's implementation of [[Tunnel]], over an HTTP/1.1 connection.
  *
  * Reads and writes go through the connection's buffers, so bytes the client
  * sent right after the request (e.g. a first websocket frame) are not lost.
  *
  * @param shutdownOutput half-closes the connection
  * @param close closes the connection
  * @param register registers a shutdown hook with the connection
  */
private[httpd] final class ServerTunnel(
  input: BufferedInput,
  output: ConnectionOutput,
  writeGuard: IoGuard,
  defaultReadTimeout: Duration,
  defaultWriteTimeout: Duration,
  shutdownOutput: () => Unit,
  close: () => Unit,
  register: (() => Unit) => Unit
) extends Tunnel:

  @volatile private var writeTimeoutValue = defaultWriteTimeout

  // tunnels have per-operation timeouts, no rates
  input.setMinRate(DataRate.Off)
  writeGuard.setMinRate(DataRate.Off)
  readTimeout(defaultReadTimeout)

  def readTimeout(timeout: Duration): Unit =
    require(timeout ne Duration.Undefined, "timeout must not be Duration.Undefined")
    timeout match
      case d: FiniteDuration if d > Duration.Zero =>
        input.setIdleTimeout(math.max(1L, math.min(d.toMillis, Int.MaxValue)).toInt)
      case _: FiniteDuration | Duration.MinusInf => input.setDeadline(System.nanoTime())
      case _ => input.setIdleTimeout(0)

  def writeTimeout(timeout: Duration): Unit =
    require(timeout ne Duration.Undefined, "timeout must not be Duration.Undefined")
    writeTimeoutValue = timeout

  def onShutdown(f: () => Unit): Unit = register(f)

  def abort(): Unit = close()

  val in: InputStream = new InputStream:
    def read(): Int = input.read()
    override def read(b: Array[Byte], off: Int, len: Int): Int =
      java.util.Objects.checkFromIndexSize(off, len, b.length)
      input.read(b, off, len)
    override def available(): Int = input.buffered

  val out: OutputStream = new OutputStream:
    private var closed = false

    private def checkOpen(): Unit =
      if closed then throw new IOException("stream closed")

    /** Each operation that may write to the socket gets its own deadline. */
    private inline def timed(inline op: Unit): Unit =
      writeGuard.setTimeout(writeTimeoutValue)
      op

    def write(b: Int): Unit =
      checkOpen()
      timed(output.write(Array(b.toByte), 0, 1))

    override def write(b: Array[Byte], off: Int, len: Int): Unit =
      java.util.Objects.checkFromIndexSize(off, len, b.length)
      checkOpen()
      timed(output.write(b, off, len))

    override def flush(): Unit =
      checkOpen()
      timed(output.flush())

    override def close(): Unit =
      if !closed then
        timed(output.flush())
        closed = true
        // with TLS, half-closing sends close_notify, which blocks too if the
        // client doesn't read
        writeGuard.setTimeout(writeTimeoutValue)
        writeGuard.guard(0)(shutdownOutput())
