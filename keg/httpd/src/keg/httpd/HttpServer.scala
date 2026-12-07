package keg.httpd

import java.io.IOException
import java.net.{
  BindException,
  InetSocketAddress,
  SocketAddress,
  StandardProtocolFamily,
  StandardSocketOptions,
  UnixDomainSocketAddress
}
import java.nio.channels.{ServerSocketChannel, SocketChannel}
import java.nio.file.{Files, LinkOption, Path}
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.{ConcurrentHashMap, CountDownLatch, Semaphore, TimeUnit}
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.duration.*

/** An address to listen on.
  *
  * `backlog` is the maximum length of the queue of pending connections. 0 uses
  * the OS default.
  */
enum Listener:
  /** A TCP socket. Port 0 picks a free port, see [[HttpServer.boundAddresses]]. */
  case Tcp(host: String, port: Int, backlog: Int = 0)

  /** A Unix domain socket, at `path` in the file system.
    *
    * If a file already exists at `path`, it is replaced if it is a stale
    * socket (nothing accepts connections on it). Binding fails if it is a
    * live socket or any other kind of file. The file is deleted when the
    * server stops.
    */
  case Unix(path: Path, backlog: Int = 0)

/** Limits and defaults that protect the server from misbehaving clients.
  *
  * @param maxRequestLineSize maximum size of the request line, in bytes.
  *   Larger requests get 414.
  * @param maxHeaderSize maximum total size of the header (or trailer) section,
  *   in bytes. Larger requests get 431.
  * @param maxHeaderCount maximum number of header (or trailer) fields. More get
  *   431.
  * @param headerTimeout deadline for reading the request line and headers,
  *   counted from the first byte of the request. Exceeding it closes the
  *   connection.
  * @param idleTimeout how long a connection may stay open without a request
  *   in progress, both before the first request and between keep-alive
  *   requests.
  * @param maxBodySize default for `Request.body(maxSize)`
  * @param bodyTimeout default for `Request.body(timeout)`
  * @param writeTimeout default for `Response.writeTimeout`, counted from when
  *   the response starts being sent
  * @param minBodyRate default for `Request.body(minRate)`
  * @param minWriteRate default for `Response.minWriteRate`
  * @param maxDrainSize if a handler leaves at most this many bytes of a
  *   request body unread, the server discards them and reuses the connection.
  *   Otherwise it closes the connection.
  * @param drainTimeout deadline for discarding unread request bodies
  * @param maxConnections maximum number of open connections, across all
  *   listeners. When reached, the server stops accepting until one closes;
  *   further clients wait in the listen backlog.
  */
case class ServerConfig(
  maxRequestLineSize: Int = 8 * 1024,
  maxHeaderSize: Int = 16 * 1024,
  maxHeaderCount: Int = 100,
  headerTimeout: FiniteDuration = 30.seconds,
  idleTimeout: FiniteDuration = 60.seconds,
  maxBodySize: Long = 10L * 1024 * 1024,
  bodyTimeout: Duration = 60.seconds,
  writeTimeout: Duration = 60.seconds,
  minBodyRate: DataRate = DataRate(240, 5.seconds),
  minWriteRate: DataRate = DataRate(240, 5.seconds),
  maxDrainSize: Long = 64 * 1024,
  drainTimeout: FiniteDuration = 5.seconds,
  maxConnections: Int = 10_000
)

/** A low-level HTTP/1.1 server.
  *
  * This server implementation is focused on efficiency and safety. It deals
  * with sockets, parses bytes into low-level HTTP elements, and makes sure
  * applications can't be DOSed by misbehaving clients (see [[ServerConfig]]).
  * Otherwise it is very minimal: routing, decoding of paths and queries, and
  * content handling are left to the application.
  *
  * The server owns message framing (content length, chunked encoding,
  * connection reuse). Applications manage everything else, see the lifecycle
  * note in [[Response]].
  *
  * @param handler A function which is invoked for every HTTP request. Each
  *   connection gets its own (virtual) thread, and requests on a connection are
  *   handled one after another on it. The application is expected to call the
  *   various methods on request and response according to its needs.
  *   Typically, a higher-level framework will hook into this. The handler must
  *   only return once it has finished sending a response, at which point this
  *   server deals with closing (or reusing) the underlying socket.
  */
class HttpServer(
  handler: (Request, Response) => Unit,
  listeners: Seq[Listener],
  config: ServerConfig = ServerConfig()
):
  @volatile private var stopping = false
  private var started = false
  private var serverChannels = Seq.empty[ServerSocketChannel]
  private var socketFiles = Seq.empty[Path] // Unix sockets to delete on stop
  private var acceptThreads = Seq.empty[Thread]
  private val connections = ConcurrentHashMap.newKeySet[Connection]()
  private val permits = Semaphore(config.maxConnections)
  private val watchdog = Watchdog()

  // accept loops and connections still running; terminated when 0
  private val live = AtomicInteger(0)
  private val terminated = CountDownLatch(1)

  /** Start serving HTTP requests.
    *
    * @throws IOException if a listener can't be bound
    * @throws IllegalStateException if already started
    */
  def start(): Unit = synchronized:
    if started then throw new IllegalStateException("server already started")
    started = true
    try
      for l <- listeners do serverChannels :+= bind(l)
    catch
      case e: IOException =>
        closeListeners()
        watchdog.stop()
        terminated.countDown()
        throw e
    live.set(serverChannels.size)
    acceptThreads = serverChannels.map: ch =>
      Thread.ofVirtual().name(s"httpd-accept-${ch.getLocalAddress}").start(() => acceptLoop(ch))

  private def bind(l: Listener): ServerSocketChannel = l match
    case Listener.Tcp(host, port, backlog) =>
      val ch = ServerSocketChannel.open()
      try
        ch.setOption(StandardSocketOptions.SO_REUSEADDR, java.lang.Boolean.TRUE)
        ch.bind(InetSocketAddress(host, port), backlog)
      catch
        case e: IOException =>
          ch.close()
          throw e
      ch
    case Listener.Unix(path, backlog) =>
      removeStaleSocket(path)
      val ch = ServerSocketChannel.open(StandardProtocolFamily.UNIX)
      try ch.bind(UnixDomainSocketAddress.of(path), backlog)
      catch
        case e: IOException =>
          ch.close()
          throw e
      socketFiles :+= path
      ch

  /** Delete the file at `path` if it is a socket that nobody listens on. */
  private def removeStaleSocket(path: Path): Unit =
    if Files.exists(path, LinkOption.NOFOLLOW_LINKS) then
      val attrs = Files.readAttributes(path, classOf[BasicFileAttributes], LinkOption.NOFOLLOW_LINKS)
      if !attrs.isOther then // regular file, directory or symlink
        throw new BindException(s"$path exists and is not a socket")
      val inUse =
        try
          SocketChannel.open(UnixDomainSocketAddress.of(path)).close()
          true
        catch case _: IOException => false
      if inUse then throw new BindException(s"$path is in use")
      Files.deleteIfExists(path)

  private def closeListeners(): Unit =
    serverChannels.foreach(ch => try ch.close() catch case _: IOException => ())
    socketFiles.foreach(p => try Files.deleteIfExists(p) catch case _: IOException => ())
    socketFiles = Seq.empty

  /** The addresses the server listens on, in the order of `listeners`: an
    * `InetSocketAddress` for TCP (useful when listening on port 0), a
    * `UnixDomainSocketAddress` for Unix domain sockets.
    */
  def boundAddresses: Seq[SocketAddress] = serverChannels.map(_.getLocalAddress)

  private def acceptLoop(ch: ServerSocketChannel): Unit =
    try
      while !stopping do
        permits.acquire()
        val socket =
          try ch.accept()
          catch
            case e: IOException =>
              permits.release()
              if !stopping then
                Connection.log.log(System.Logger.Level.WARNING, "error accepting connection", e)
                Thread.sleep(10) // e.g. out of file descriptors; don't spin
              null
        if socket != null then
          val c = Connection(socket, handler, config, watchdog, () => stopping)
          connections.add(c)
          live.incrementAndGet()
          Thread.ofVirtual().start: () =>
            try c.run()
            finally
              connections.remove(c)
              permits.release()
              exit()
    catch case _: InterruptedException => ()
    finally exit()

  private def exit(): Unit =
    if live.decrementAndGet() == 0 then
      watchdog.stop()
      terminated.countDown()

  /** Stop the server gracefully.
    *
    * Stops accepting connections and closes idle ones. Requests in progress
    * are allowed to finish, after which their connections are closed. Open
    * tunnels are notified of the shutdown, see [[Tunnel.onShutdown]].
    *
    * Returns immediately. Use [[awaitTermination]] to wait, and [[kill]] to
    * force a stop.
    */
  def stop(): Unit = synchronized:
    stopping = true
    closeListeners()
    acceptThreads.foreach(_.interrupt()) // if waiting for a permit
    connections.forEach(_.shutdown())
    started = true
    if live.get() == 0 then // nothing was running (or no listeners)
      watchdog.stop()
      terminated.countDown()

  /** Stop the server immediately (closes all connections and interrupts all
    * worker threads).
    */
  def kill(): Unit =
    stop()
    connections.forEach(_.kill())

  /** Wait until the server has finished.
    *
    * @return true if the server finished, false if the timeout passed first
    */
  def awaitTermination(timeout: Duration = Duration.Inf): Boolean =
    timeout match
      case d: FiniteDuration => terminated.await(d.toNanos, TimeUnit.NANOSECONDS)
      case _ =>
        terminated.await()
        true
