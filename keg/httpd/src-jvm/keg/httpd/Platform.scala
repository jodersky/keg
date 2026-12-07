package keg.httpd

import java.io.IOException
import java.net.{InetSocketAddress, SocketAddress, StandardProtocolFamily, StandardSocketOptions, UnixDomainSocketAddress}
import java.nio.ByteBuffer
import java.nio.channels.{FileChannel, ServerSocketChannel, SocketChannel}
import java.nio.file.Path

/** Sockets and threads on the JVM: NIO channels, virtual threads. */
private[httpd] object Platform:

  /** Start a thread for a connection or a helper task. Virtual on the JVM. */
  def startThread(name: String)(body: => Unit): Thread =
    Thread.ofVirtual().name(name).start(() => body)

  def listenTcp(host: String, port: Int, backlog: Int): Acceptor =
    val ch = ServerSocketChannel.open()
    try
      ch.setOption(StandardSocketOptions.SO_REUSEADDR, java.lang.Boolean.TRUE)
      ch.bind(InetSocketAddress(host, port), backlog)
    catch
      case e: IOException =>
        ch.close()
        throw e
    ChannelAcceptor(ch, tcp = true)

  def listenUnix(path: Path, backlog: Int): Acceptor =
    val ch = ServerSocketChannel.open(StandardProtocolFamily.UNIX)
    try ch.bind(UnixDomainSocketAddress.of(path), backlog)
    catch
      case e: IOException =>
        ch.close()
        throw e
    ChannelAcceptor(ch, tcp = false)

  /** Connect to a Unix domain socket. */
  def connectUnix(path: Path): Conn = ChannelConn(SocketChannel.open(UnixDomainSocketAddress.of(path)))

  private final class ChannelAcceptor(ch: ServerSocketChannel, tcp: Boolean) extends Acceptor:
    val localAddress: SocketAddress = ch.getLocalAddress
    def accept(): Conn =
      val s = ch.accept()
      if tcp then s.setOption(StandardSocketOptions.TCP_NODELAY, java.lang.Boolean.TRUE)
      ChannelConn(s)
    def close(): Unit = ch.close()

  private final class ChannelConn(ch: SocketChannel) extends Conn:
    val remoteAddress: SocketAddress = ch.getRemoteAddress
    def read(dst: ByteBuffer): Int = ch.read(dst)
    def write(src: ByteBuffer): Int = ch.write(src)
    def write(srcs: Array[ByteBuffer], offset: Int, length: Int): Long = ch.write(srcs, offset, length)
    def write(srcs: Array[ByteBuffer]): Long = ch.write(srcs)
    def isOpen: Boolean = ch.isOpen
    def close(): Unit = ch.close()
    def shutdownInput(): Unit = ch.shutdownInput()
    def shutdownOutput(): Unit = ch.shutdownOutput()
    def transferFrom(file: FileChannel, position: Long, count: Long): Long =
      file.transferTo(position, count, ch) // sendfile
