package keg.httpd
package io

import java.io.IOException
import java.net.{BindException, Inet4Address, Inet6Address, InetAddress, InetSocketAddress, SocketAddress, UnixDomainSocketAddress}
import java.nio.ByteBuffer
import java.nio.channels.{AsynchronousCloseException, ClosedChannelException, FileChannel}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Path
import java.util.concurrent.atomic.{AtomicBoolean, AtomicLong}

import scala.scalanative.libc.string.{memset, strerror}
import scala.scalanative.posix.arpa.inet.{htons, ntohs}
import scala.scalanative.posix.errno.{EAGAIN, ECONNABORTED, EINTR, errno}
import scala.scalanative.posix.netinet.in.{sockaddr_in, sockaddr_in6, IPPROTO_TCP}
import scala.scalanative.posix.netinet.tcp.TCP_NODELAY
import scala.scalanative.posix.poll.{poll, struct_pollfd, POLLIN}
import scala.scalanative.posix.pollOps.*
import scala.scalanative.posix.signal.{signal, SIGPIPE, SIG_IGN}
import scala.scalanative.posix.sys.socket
import scala.scalanative.posix.sys.socket.{sockaddr, sockaddr_storage, socklen_t}
import scala.scalanative.posix.sys.socketOps.*
import scala.scalanative.posix.sys.uio.{iovec, writev}
import scala.scalanative.posix.sys.uioOps.*
import scala.scalanative.posix.sys.un.sockaddr_un
import scala.scalanative.posix.sys.unOps.*
import scala.scalanative.posix.unistd
import scala.scalanative.unsafe.*
import scala.scalanative.unsigned.*

/** Sockets and threads on Scala Native: POSIX sockets, platform threads.
  *
  * Platform threads rather than virtual ones: a virtual thread blocked in a
  * system call holds on to its carrier, and the carrier pool can only add a
  * limited number of replacements. With one OS thread per connection, there
  * is no such limit (at the cost of an OS thread per connection).
  */
private[httpd] object Platform:

  // A write to a connection closed by the peer must fail with EPIPE, not
  // kill the process.
  signal(SIGPIPE, SIG_IGN)

  def startThread(name: String)(body: => Unit): Thread =
    Thread.ofPlatform().name(name).daemon(true).start(() => body)

  /** Scala Native has no TLS implementation (see [[Tls]]). */
  def loadTls(files: Tls.Files): (Tls.Context, AutoCloseable) =
    throw new UnsupportedOperationException("TLS is not supported on Scala Native")

  /** Unreachable: a `Tls.Context` can't be created on Scala Native (see
    * [[Tls]]), and `loadTls` fails.
    */
  def startTls(socket: StreamSocket, tls: Tls.Context, http2: Boolean): (StreamSocket, Option[javax.net.ssl.SSLSession], String) =
    throw new UnsupportedOperationException("TLS is not supported on Scala Native")

  def listenTcp(host: String, port: Int, backlog: Int): ListeningSocket =
    val address = InetAddress.getByName(host)
    val family = if address.isInstanceOf[Inet6Address] then socket.AF_INET6 else socket.AF_INET
    val fd = open(family)
    try
      val one = stackalloc[CInt]()
      !one = 1
      check(socket.setsockopt(fd, socket.SOL_SOCKET, socket.SO_REUSEADDR, one, sizeof[CInt].toUInt), "setsockopt")
      val storage = stackalloc[sockaddr_storage]()
      val len = toSockaddr(InetSocketAddress(address, port), storage)
      bindAndListen(fd, storage.asInstanceOf[Ptr[sockaddr]], len, backlog, s"$host:$port")
      Listening(Fd(fd), localAddress(fd), tcp = true)
    catch
      case e: Throwable =>
        unistd.close(fd)
        throw e

  def listenUnix(path: Path, backlog: Int): ListeningSocket =
    val fd = open(socket.AF_UNIX)
    try
      val addr = stackalloc[sockaddr_un]()
      val len = toSockaddrUn(path, addr)
      bindAndListen(fd, addr.asInstanceOf[Ptr[sockaddr]], len, backlog, path.toString)
      Listening(Fd(fd), UnixDomainSocketAddress.of(path), tcp = false)
    catch
      case e: Throwable =>
        unistd.close(fd)
        throw e

  def connectUnix(path: Path): StreamSocket =
    val fd = open(socket.AF_UNIX)
    try
      val addr = stackalloc[sockaddr_un]()
      val len = toSockaddrUn(path, addr)
      var r = socket.connect(fd, addr.asInstanceOf[Ptr[sockaddr]], len)
      while r < 0 && errno == EINTR do r = socket.connect(fd, addr.asInstanceOf[Ptr[sockaddr]], len)
      check(r, s"connect to $path")
      Connected(Fd(fd), UnixDomainSocketAddress.of(path))
    catch
      case e: Throwable =>
        unistd.close(fd)
        throw e

  // --- helpers ---------------------------------------------------------------

  private def open(family: CInt): CInt =
    check(socket.socket(family, socket.SOCK_STREAM, 0), "socket")

  private def bindAndListen(fd: CInt, addr: Ptr[sockaddr], len: socklen_t, backlog: Int, what: String): Unit =
    if socket.bind(fd, addr, len) < 0 then
      throw new BindException(s"$what: ${lastError()}")
    check(socket.listen(fd, backlog), "listen")

  private def lastError(): String = fromCString(strerror(errno))

  private def check(r: CInt, what: String): CInt =
    if r < 0 then throw new IOException(s"$what: ${lastError()}")
    r

  private def toSockaddr(address: InetSocketAddress, storage: Ptr[sockaddr_storage]): socklen_t =
    memset(storage, 0, sizeof[sockaddr_storage])
    val bytes = address.getAddress.getAddress
    val port = htons(address.getPort.toUShort)
    address.getAddress match
      case _: Inet4Address =>
        val sin = storage.asInstanceOf[Ptr[sockaddr_in]]
        storage.asInstanceOf[Ptr[sockaddr]].sa_family = socket.AF_INET.toUShort
        sin._2 = port
        val p = sin.at3.asInstanceOf[Ptr[Byte]]
        for i <- 0 until 4 do p(i) = bytes(i)
        sizeof[sockaddr_in].toUInt
      case _ =>
        val sin6 = storage.asInstanceOf[Ptr[sockaddr_in6]]
        storage.asInstanceOf[Ptr[sockaddr]].sa_family = socket.AF_INET6.toUShort
        sin6._2 = port
        val p = sin6.at4.asInstanceOf[Ptr[Byte]]
        for i <- 0 until 16 do p(i) = bytes(i)
        sizeof[sockaddr_in6].toUInt

  private def toSockaddrUn(path: Path, addr: Ptr[sockaddr_un]): socklen_t =
    val bytes = path.toString.getBytes(UTF_8)
    if bytes.length >= 104 then throw new IOException(s"unix socket path too long: $path")
    memset(addr, 0, sizeof[sockaddr_un])
    addr.sun_family = socket.AF_UNIX.toUShort
    val p = addr.at2.asInstanceOf[Ptr[Byte]]
    for i <- bytes.indices do p(i) = bytes(i)
    sizeof[sockaddr_un].toUInt

  private def fromSockaddr(storage: Ptr[sockaddr_storage], unixPath: Path | Null): SocketAddress =
    val family = storage.asInstanceOf[Ptr[sockaddr]].sa_family.toInt
    if family == socket.AF_INET then
      val sin = storage.asInstanceOf[Ptr[sockaddr_in]]
      val p = sin.at3.asInstanceOf[Ptr[Byte]]
      val bytes = Array.tabulate[Byte](4)(i => p(i))
      InetSocketAddress(InetAddress.getByAddress(bytes), ntohs(sin._2).toInt)
    else if family == socket.AF_INET6 then
      val sin6 = storage.asInstanceOf[Ptr[sockaddr_in6]]
      val p = sin6.at4.asInstanceOf[Ptr[Byte]]
      val bytes = Array.tabulate[Byte](16)(i => p(i))
      InetSocketAddress(InetAddress.getByAddress(bytes), ntohs(sin6._2).toInt)
    else // AF_UNIX: clients are usually unnamed
      UnixDomainSocketAddress.of(if unixPath == null then "" else unixPath.toString)

  private def localAddress(fd: CInt): SocketAddress =
    val storage = stackalloc[sockaddr_storage]()
    val len = stackalloc[socklen_t]()
    !len = sizeof[sockaddr_storage].toUInt
    check(socket.getsockname(fd, storage.asInstanceOf[Ptr[sockaddr]], len), "getsockname")
    fromSockaddr(storage, null)

  /** A file descriptor that can be closed from any thread while others use
    * it. Closing shuts the socket down, which wakes up blocked calls; the
    * descriptor itself is closed once no call is in progress, so that its
    * number can't be reused by a new socket under a call still running.
    */
  private final class Fd(fd: CInt):
    private val state = AtomicLong(0) // Closed flag | calls in progress
    private val released = AtomicBoolean(false)

    def isOpen: Boolean = (state.get() & Fd.Closed) == 0

    inline def use[A](inline op: CInt => A): A =
      var s = state.get()
      while
        if (s & Fd.Closed) != 0 then throw new ClosedChannelException()
        !state.compareAndSet(s, s + 1)
      do s = state.get()
      try op(fd)
      finally
        if state.decrementAndGet() == Fd.Closed then release()

    def shutdown(how: CInt): Unit =
      if isOpen then socket.shutdown(fd, how)

    def close(): Unit =
      var s = state.get()
      while (s & Fd.Closed) == 0 && !state.compareAndSet(s, s | Fd.Closed) do s = state.get()
      if (s & Fd.Closed) == 0 then
        socket.shutdown(fd, socket.SHUT_RDWR)
        if state.get() == Fd.Closed then release()

    private def release(): Unit =
      if released.compareAndSet(false, true) then unistd.close(fd)

  private object Fd:
    final val Closed = 1L << 62

  private final class Listening(fd: Fd, val localAddress: SocketAddress, tcp: Boolean) extends ListeningSocket:
    def accept(): StreamSocket =
      while true do
        if !fd.isOpen then throw new AsynchronousCloseException()
        // wait with a timeout, to notice close() on all platforms (on Linux,
        // shutdown() also wakes up accept(), but not on macOS)
        val ready = fd.use: f =>
          val pfd = stackalloc[struct_pollfd]()
          pfd.fd = f
          pfd.events = POLLIN.toShort
          poll(pfd, 1.toUInt, 200)
        if ready > 0 then
          val storage = stackalloc[sockaddr_storage]()
          val len = stackalloc[socklen_t]()
          !len = sizeof[sockaddr_storage].toUInt
          val c = fd.use(f => socket.accept(f, storage.asInstanceOf[Ptr[sockaddr]], len))
          if c >= 0 then
            if tcp then
              val one = stackalloc[CInt]()
              !one = 1
              socket.setsockopt(c, IPPROTO_TCP, TCP_NODELAY, one, sizeof[CInt].toUInt)
            return Connected(Fd(c), fromSockaddr(storage, null))
          val e = errno
          if e != EINTR && e != EAGAIN && e != ECONNABORTED then
            if !fd.isOpen then throw new AsynchronousCloseException()
            throw new IOException(s"accept: ${lastError()}")
        else if ready < 0 && errno != EINTR then
          throw new IOException(s"poll: ${lastError()}")
      throw new IllegalStateException("unreachable")

    def close(): Unit = fd.close()

  private final class Connected(fd: Fd, val remoteAddress: SocketAddress) extends StreamSocket:

    def close(): Unit = fd.close()
    def shutdownInput(): Unit = fd.shutdown(socket.SHUT_RD)
    def shutdownOutput(): Unit = fd.shutdown(socket.SHUT_WR)

    def read(b: Array[Byte], off: Int, len: Int): Int =
      checkRange(b.length, off, len)
      if len == 0 then return 0
      val n = fd.use: f =>
        var r = unistd.read(f, b.at(off), len.toCSize).toInt
        while r < 0 && errno == EINTR do r = unistd.read(f, b.at(off), len.toCSize).toInt
        r
      if n < 0 then throw new IOException(s"read: ${lastError()}")
      if n == 0 then -1 else n

    def write(b: Array[Byte], off: Int, len: Int): Int =
      checkRange(b.length, off, len)
      if len == 0 then return 0
      val n = fd.use: f =>
        var r = unistd.write(f, b.at(off), len.toCSize).toInt
        while r < 0 && errno == EINTR do r = unistd.write(f, b.at(off), len.toCSize).toInt
        r
      if n < 0 then throw new IOException(s"write: ${lastError()}")
      n

    def write(bufs: Array[ByteBuffer], off: Int, len: Int): Long =
      val count = math.min(len, 64)
      val iov = stackalloc[iovec](count)
      var i = 0
      while i < count do
        val b = bufs(off + i)
        val v = iov + i
        if b.hasRemaining then
          v.iov_base = b.array().at(b.arrayOffset() + b.position())
          v.iov_len = b.remaining.toCSize
        else
          v.iov_base = null
          v.iov_len = 0.toCSize
        i += 1
      val n = fd.use: f =>
        var r = writev(f, iov, count).toLong
        while r < 0 && errno == EINTR do r = writev(f, iov, count).toLong
        r
      if n < 0 then throw new IOException(s"write: ${lastError()}")
      // advance the buffers
      var left = n
      i = 0
      while left > 0 && i < count do
        val b = bufs(off + i)
        val k = math.min(left, b.remaining.toLong).toInt
        b.position(b.position() + k)
        left -= k
        i += 1
      n

    def sendFile(file: FileChannel, position: Long, count: Long): Long =
      // no sendfile: copy through a buffer
      val buf = new Array[Byte](math.min(count, 64 * 1024L).toInt)
      val n = file.read(ByteBuffer.wrap(buf), position)
      if n <= 0 then 0
      else
        var done = 0
        while done < n do done += write(buf, done, n - done)
        n

  /** Native pointers into arrays aren't bounds-checked. */
  private def checkRange(length: Int, off: Int, len: Int): Unit =
    if off < 0 || len < 0 || len > length - off then
      throw new IndexOutOfBoundsException(s"range [$off, $off + $len) out of bounds for length $length")
