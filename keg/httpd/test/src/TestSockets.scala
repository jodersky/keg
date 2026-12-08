package keg.httpd

import keg.httpd.io.*
import java.io.{InputStream, OutputStream}
import java.net.SocketAddress
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files

/** Sockets for tests, on both platforms. */
object TestSockets:

  /** Two connected sockets: (server side, client side). */
  def pair(): (StreamSocket, StreamSocket) =
    val dir = Files.createTempDirectory("httpd-test")
    val path = dir.resolve("p.sock")
    val listener = Platform.listenUnix(path, 1)
    try
      val client = Platform.connectUnix(path)
      (listener.accept(), client)
    finally
      listener.close()
      Files.deleteIfExists(path)
      Files.delete(dir)

  /** A socket for unit tests: override what the test uses. */
  abstract class Stub extends StreamSocket:
    def remoteAddress: SocketAddress = throw UnsupportedOperationException()
    def read(b: Array[Byte], off: Int, len: Int): Int = throw UnsupportedOperationException()
    def write(b: Array[Byte], off: Int, len: Int): Int = throw UnsupportedOperationException()
    def write(bufs: Array[ByteBuffer], off: Int, len: Int): Long = throw UnsupportedOperationException()
    def sendFile(file: FileChannel, position: Long, count: Long): Long = throw UnsupportedOperationException()
    def shutdownInput(): Unit = ()
    def shutdownOutput(): Unit = ()
    def close(): Unit = ()

  /** A socket that reads from a stream. */
  def input(in: InputStream): StreamSocket = new Stub:
    override def read(b: Array[Byte], off: Int, len: Int): Int = in.read(b, off, len)

  def inputStream(s: StreamSocket): InputStream = new InputStream:
    def read(): Int =
      val b = new Array[Byte](1)
      if read(b, 0, 1) == -1 then -1 else b(0) & 0xff
    override def read(b: Array[Byte], off: Int, len: Int): Int =
      if len == 0 then 0 else s.read(b, off, len)

  def outputStream(s: StreamSocket): OutputStream = new OutputStream:
    def write(b: Int): Unit = write(Array(b.toByte), 0, 1)
    override def write(b: Array[Byte], off: Int, len: Int): Unit =
      var done = 0
      while done < len do done += s.write(b, off + done, len - done)
