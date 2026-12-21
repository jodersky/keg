package keg.httpd
package io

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

  def listenTcp(host: String, port: Int, backlog: Int): ListeningSocket =
    val ch = ServerSocketChannel.open()
    try
      ch.setOption(StandardSocketOptions.SO_REUSEADDR, java.lang.Boolean.TRUE)
      ch.bind(InetSocketAddress(host, port), backlog)
    catch
      case e: IOException =>
        ch.close()
        throw e
    ChannelListener(ch, tcp = true)

  def listenUnix(path: Path, backlog: Int): ListeningSocket =
    val ch = ServerSocketChannel.open(StandardProtocolFamily.UNIX)
    try ch.bind(UnixDomainSocketAddress.of(path), backlog)
    catch
      case e: IOException =>
        ch.close()
        throw e
    ChannelListener(ch, tcp = false)

  /** Load the credentials of `files`, and reload them when they change
    * until the returned watcher is closed.
    */
  def loadTls(files: Tls.Files): (Tls.Context, AutoCloseable) =
    TlsFiles.load(files)

  /** Wrap `socket` in TLS, as a server, and do the handshake.
    *
    * @param http2 whether to offer HTTP/2 with ALPN
    * @return the socket, the session, and the protocol chosen with ALPN
    *   (empty if the client didn't ask)
    */
  def startTls(socket: StreamSocket, tls: Tls.Context, http2: Boolean): (StreamSocket, Option[javax.net.ssl.SSLSession], String) =
    val engine = tls.context.createSSLEngine()
    engine.setUseClientMode(false)
    val params = engine.getSSLParameters
    tls.clientAuth match
      case ClientAuth.Off => ()
      case ClientAuth.Requested => params.setWantClientAuth(true)
      case ClientAuth.Required => params.setNeedClientAuth(true)
    params.setApplicationProtocols(if http2 then Array("h2", "http/1.1") else Array("http/1.1"))
    tls.configure(params)
    engine.setSSLParameters(params)
    val s = TlsSocket(socket, engine)
    val session = s.handshake()
    (s, Some(session), Option(engine.getApplicationProtocol).getOrElse(""))

  /** Connect to a Unix domain socket. */
  def connectUnix(path: Path): StreamSocket = ChannelSocket(SocketChannel.open(UnixDomainSocketAddress.of(path)))

  private final class ChannelListener(ch: ServerSocketChannel, tcp: Boolean) extends ListeningSocket:
    val localAddress: SocketAddress = ch.getLocalAddress
    def accept(): StreamSocket =
      val s = ch.accept()
      if tcp then s.setOption(StandardSocketOptions.TCP_NODELAY, java.lang.Boolean.TRUE)
      ChannelSocket(s)
    def close(): Unit = ch.close()

  /** Heap buffers are passed to the channel, which copies them through a
    * temporary direct buffer.
    */
  private final class ChannelSocket(ch: SocketChannel) extends StreamSocket:
    val remoteAddress: SocketAddress = ch.getRemoteAddress
    def read(b: Array[Byte], off: Int, len: Int): Int = ch.read(ByteBuffer.wrap(b, off, len))
    def write(b: Array[Byte], off: Int, len: Int): Int = ch.write(ByteBuffer.wrap(b, off, len))
    def write(bufs: Array[ByteBuffer], off: Int, len: Int): Long = ch.write(bufs, off, len)
    def sendFile(file: FileChannel, position: Long, count: Long): Long =
      file.transferTo(position, count, ch)
    def close(): Unit = ch.close()
    def shutdownInput(): Unit = ch.shutdownInput()
    def shutdownOutput(): Unit = ch.shutdownOutput()
