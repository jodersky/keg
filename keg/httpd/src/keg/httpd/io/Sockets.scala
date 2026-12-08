package keg.httpd
package io

import java.io.Closeable
import java.net.SocketAddress
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/** A connected stream socket: TCP or Unix domain. Implemented with NIO
  * channels on the JVM, and with POSIX calls on Scala Native (see
  * `Platform`).
  *
  * Operations block. Writes block until at least one byte is written, and
  * may write fewer bytes than given.
  *
  * `close()`, `shutdownInput()` and `shutdownOutput()` may be called from any
  * thread, and wake up blocked operations: that's how timeouts and `kill()`
  * work. After `shutdownInput()`, reads return -1; after `close()`, reads and
  * writes throw.
  */
private[httpd] trait StreamSocket extends Closeable:

  def remoteAddress: SocketAddress

  /** Read up to `len` bytes into `b`, blocking until at least one is
    * available.
    *
    * @return the number of bytes read, or -1 at the end of the stream
    */
  def read(b: Array[Byte], off: Int, len: Int): Int

  /** Write up to `len` bytes of `b`.
    *
    * @return the number of bytes written
    */
  def write(b: Array[Byte], off: Int, len: Int): Int

  /** Write the remaining bytes of `bufs(off until off + len)`, in order, in
    * one system call (`writev`), and advance their positions past what was
    * written. The buffers must be backed by arrays.
    *
    * @return the number of bytes written
    */
  def write(bufs: Array[ByteBuffer], off: Int, len: Int): Long

  /** Write up to `count` bytes of `file` from `position`, without copying them
    * through the JVM where the platform allows (`sendfile`).
    *
    * @return the number of bytes written; 0 at the end of the file
    */
  def sendFile(file: FileChannel, position: Long, count: Long): Long

  def shutdownInput(): Unit
  def shutdownOutput(): Unit

/** A socket listening for connections. `close()` may be called from any
  * thread, and makes a blocked `accept()` throw.
  */
private[httpd] trait ListeningSocket extends Closeable:
  def accept(): StreamSocket
  def localAddress: SocketAddress
