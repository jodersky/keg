package keg.httpd

import java.io.Closeable
import java.net.SocketAddress
import java.nio.channels.{FileChannel, GatheringByteChannel, ReadableByteChannel}

/** A connected socket, as httpd uses it. Implemented with NIO channels on the
  * JVM, and with POSIX calls on Scala Native (see `Platform`).
  *
  * Reads and writes block. `close()`, `shutdownInput()` and
  * `shutdownOutput()` may be called from any thread, and wake up blocked
  * operations: that's how timeouts and `kill()` work.
  */
private[httpd] trait Conn extends ReadableByteChannel, GatheringByteChannel:
  def remoteAddress: SocketAddress
  def shutdownInput(): Unit
  def shutdownOutput(): Unit

  /** Write up to `count` bytes of `file` from `position`.
    *
    * @return the number of bytes written; 0 at the end of the file
    */
  def transferFrom(file: FileChannel, position: Long, count: Long): Long

/** A listening socket. `close()` may be called from any thread, and makes a
  * blocked `accept()` throw.
  */
private[httpd] trait Acceptor extends Closeable:
  def accept(): Conn
  def localAddress: SocketAddress
