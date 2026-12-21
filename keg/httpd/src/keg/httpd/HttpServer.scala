package keg.httpd

import keg.httpd.io.{ListeningSocket, Platform, Watchdog}
import keg.httpd.transport.Connection
import java.io.IOException
import java.net.{BindException, SocketAddress}
import java.nio.file.{Files, LinkOption, Path}
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.{ConcurrentHashMap, CountDownLatch, Semaphore, TimeUnit}
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.duration.*

/** An address to listen on.
  *
  * `backlog` is the maximum length of the queue of pending connections. 0, the
  * default, uses the system's maximum (`net.core.somaxconn` on Linux): when
  * many clients connect at once, connections that don't fit in the queue are
  * retried by the client after a second or more. With `tls` other than
  * [[Tls.Off]], the default, connections are encrypted (HTTPS).
  */
enum Listener:
  /** A TCP socket. Port 0 picks a free port, see [[HttpServer.boundAddresses]].
    * The default host, `::`, accepts connections on all interfaces (over IPv4
    * too, on a dual-stack system).
    */
  case Tcp(host: String = "::", port: Int, backlog: Int = 0, tls: Tls = Tls.Off)

  /** A Unix domain socket, at `path` in the file system.
    *
    * If a file already exists at `path`, it is replaced if it is a stale
    * socket (nothing accepts connections on it). Binding fails if it is a
    * live socket or any other kind of file. The file is deleted when the
    * server stops.
    */
  case Unix(path: Path, backlog: Int = 0, tls: Tls = Tls.Off)

  def tls: Tls

/** TLS settings of a listener. Only supported on the JVM: Scala Native has no
  * TLS implementation. There, programs that create a [[Tls.Context]] don't
  * link, and a listener with [[Tls.Files]] fails to start.
  *
  * The handshake runs on the connection's thread, and must finish within the
  * server's `headerTimeout`. A failed handshake closes the connection. The
  * session is available as [[Request.tlsSession]].
  *
  * ALPN: `h2` (unless HTTP/2 is disabled, see [[Http2Config]]) and
  * `http/1.1` are offered to clients that ask for a protocol; a client that
  * only accepts others fails the handshake.
  */
sealed trait Tls

// No case class and no lambda over SSL types: Scala Native refuses to link
// code that uses javax.net.ssl, even code that never runs. Shared code only
// passes these types around, so that servers without TLS link.
object Tls:
  private val keepParameters: Any => Unit = _ => ()

  /** No TLS: connections are not encrypted (plain HTTP). */
  case object Off extends Tls

  /** TLS with credentials from an `SSLContext`, for full control.
    *
    * @param context provides the server's keys and the certificates trusted
    *   for client authentication. Its key manager also chooses the
    *   certificate by server name (SNI), and can be replaced to reload
    *   certificates.
    * @param clientAuth whether to ask clients for a certificate
    * @param configure adjusts the parameters of each connection, e.g.
    *   protocols or cipher suites, after httpd has set client authentication
    *   and ALPN
    */
  final class Context(
    val context: javax.net.ssl.SSLContext,
    val clientAuth: ClientAuth = ClientAuth.Off,
    val configure: javax.net.ssl.SSLParameters => Unit = keepParameters
  ) extends Tls

  /** TLS with credentials from PEM files, reloaded when they change.
    *
    * The server has one or more identities, each a key and a certificate.
    * For each connection, the identity is chosen by the name the client asks
    * for (SNI) and the key types it supports: the first that matches, else
    * the first identity. A certificate that has expired is only chosen if no
    * other matches. A single identity with a certificate for several names
    * (or a wildcard) serves them all.
    *
    * The files are read when the server starts: a missing or invalid file
    * fails [[HttpServer.start]]. From then on, the directories of the files
    * are watched until the server stops. When something in them changes, all
    * files are read again and replace the credentials for new connections. If
    * any is invalid, e.g. because a key no longer matches its certificate
    * while the files are being replaced one by one, all previous credentials
    * are kept (and a warning is logged) until the next change. This works for
    * files replaced in place as well as for Kubernetes secrets, which swap a
    * symbolic link to the directory of the files.
    *
    * Client authentication is the same for all identities: the handshake
    * can't depend on the name, which a client can change on a connection, by
    * resuming a session or sending requests for another name (HTTP/2 shares
    * a connection between names that a certificate covers). An application
    * that treats names differently decides per request, e.g. with
    * `ClientAuth.Requested` and a check of the certificate.
    *
    * @param identities the keys and certificates of the server, at least one
    * @param clientCas the certificates of the authorities trusted for client
    *   certificates. Each file can contain several certificates.
    * @param clientAuth whether to ask clients for a certificate. Requires
    *   `clientCas`, which are only used if clients are asked.
    */
  final case class Files(
    identities: Seq[Identity],
    clientCas: Seq[Path] = Seq.empty,
    clientAuth: ClientAuth = ClientAuth.Off
  ) extends Tls:
    require(identities.nonEmpty, "at least one identity is required")
    require(
      clientAuth == ClientAuth.Off || clientCas.nonEmpty,
      s"client authentication ($clientAuth) requires clientCas"
    )
    require(
      clientAuth != ClientAuth.Off || clientCas.isEmpty,
      "clientCas are only used with client authentication, set clientAuth"
    )

  object Files:
    /** A single identity, without client authentication. */
    def apply(key: Path, cert: Path): Files = Files(Seq(Identity(key, cert)))

    /** A single identity, with client authentication. */
    def apply(key: Path, cert: Path, clientCas: Seq[Path], clientAuth: ClientAuth): Files =
      Files(Seq(Identity(key, cert)), clientCas, clientAuth)

  /** A key and its certificate, see [[Files]].
    *
    * @param key the private key, PKCS#8 (`BEGIN PRIVATE KEY`): RSA, EC or
    *   EdDSA, unencrypted. Other formats can be converted with
    *   `openssl pkcs8 -topk8 -nocrypt`.
    * @param cert the certificate, followed by the intermediate certificates
    *   of its chain, if any (e.g. a `fullchain.pem`)
    */
  final case class Identity(key: Path, cert: Path)

/** Whether a TLS listener asks clients for a certificate. */
enum ClientAuth:
  /** Don't ask. */
  case Off

  /** Ask, but accept clients without one. A certificate that is sent must be
    * valid. The application decides what to do with it, see
    * [[Request.tlsSession]].
    */
  case Requested

  /** Refuse clients without a valid certificate (the handshake fails). */
  case Required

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
  * @param http2 HTTP/2 support and its limits
  */
case class ServerConfig(
  maxRequestLineSize: Int = 8 * 1024,
  maxHeaderSize: Int = 16 * 1024,
  maxHeaderCount: Int = 100,
  headerTimeout: FiniteDuration = 30.seconds,
  idleTimeout: FiniteDuration = 60.seconds,
  maxBodySize: Long = 100 * 1024,
  bodyTimeout: Duration = 60.seconds,
  writeTimeout: Duration = 60.seconds,
  minBodyRate: DataRate = DataRate(240, 5.seconds),
  minWriteRate: DataRate = DataRate(240, 5.seconds),
  maxDrainSize: Long = 64 * 1024,
  drainTimeout: FiniteDuration = 5.seconds,
  maxConnections: Int = 10_000,
  http2: Http2Config = Http2Config()
)

/** HTTP/2 (RFC 9113).
  *
  * In cleartext, a client that starts the connection with HTTP/2's preface
  * ("prior knowledge") is served with HTTP/2. Over TLS, it is offered with
  * ALPN (`h2`), on the JVM. The other limits of [[ServerConfig]] apply to each
  * stream as they do to each HTTP/1.1 request; `idleTimeout` applies while a
  * connection has no streams.
  *
  * @param enabled whether to serve HTTP/2 at all
  * @param maxConcurrentStreams how many requests a client may have in
  *   progress at once on a connection. A request counts until its handler
  *   returns.
  * @param streamWindowSize how many bytes of a request body a client may
  *   send ahead of the application reading them. At least 65535.
  * @param connectionWindowSize the same, for all of a connection's requests
  *   together: it bounds the memory a connection uses for request bodies. At
  *   least 65535.
  */
case class Http2Config(
  enabled: Boolean = true,
  maxConcurrentStreams: Int = 100,
  streamWindowSize: Int = 256 * 1024,
  connectionWindowSize: Int = 1024 * 1024
):
  require(maxConcurrentStreams > 0, "maxConcurrentStreams must be positive")
  require(streamWindowSize >= 65535, "streamWindowSize must be at least 65535")
  require(connectionWindowSize >= 65535, "connectionWindowSize must be at least 65535")

/** A low-level HTTP/1.1 and HTTP/2 server.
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
  * A started server keeps the process alive until it has terminated (see
  * [[awaitTermination]]). To stop gracefully when the process is asked to
  * (SIGTERM, e.g. from systemd), stop it in a shutdown hook:
  * {{{
  * server.start()
  * sys.addShutdownHook:
  *   server.stop()
  *   server.awaitTermination() // the process exits when the hook returns
  * }}}
  * If stopping takes too long, it's up to the supervisor to kill the process.
  *
  * On the JVM, connections are served on virtual threads, which the JDK
  * schedules. When the server is saturated (every carrier thread busy), the
  * JDK's scheduler favours the threads that are already running: a new
  * connection can then wait seconds before it is served. Running the JVM with
  * `-Djdk.pollerMode=1` makes scheduling fair, at a cost in throughput (a fifth
  * in our load tests).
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
  private var acceptors = Seq.empty[ListeningSocket]
  private var socketFiles = Seq.empty[Path] // Unix sockets to delete on stop
  private var tlsWatchers = Seq.empty[AutoCloseable] // of Tls.Files, closed on stop
  private var acceptThreads = Seq.empty[Thread]
  private val connections = ConcurrentHashMap.newKeySet[Connection]()
  private val permits = Semaphore(config.maxConnections)
  private val watchdog = Watchdog()

  // accept loops and connections still running; terminated when 0
  private val live = AtomicInteger(0)
  private val terminated = CountDownLatch(1)

  // a non-daemon thread, alive until termination: keeps the process alive
  // (the server's other threads are daemons, as virtual threads always are)
  @volatile private[httpd] var keepAlive: Thread | Null = null

  /** Start serving HTTP requests.
    *
    * @throws IOException if a listener can't be bound, or the files of a
    *   [[Tls.Files]] can't be read
    * @throws java.security.GeneralSecurityException if the files of a
    *   [[Tls.Files]] are invalid
    * @throws IllegalStateException if already started
    */
  def start(): Unit = synchronized:
    if started then throw new IllegalStateException("server already started")
    started = true
    val contexts =
      try
        val cs = listeners.map(l => loadTls(l.tls))
        for l <- listeners do acceptors :+= bind(l)
        cs
      catch
        case e: Exception =>
          closeListeners()
          watchdog.stop()
          terminated.countDown()
          throw e
    live.set(acceptors.size)
    keepAlive = Thread.ofPlatform().name("httpd-server").daemon(false).start: () =>
      while terminated.getCount > 0 do
        try terminated.await()
        catch case _: InterruptedException => ()
    acceptThreads = acceptors.zip(contexts).map: (a, tls) =>
      Platform.startThread(s"httpd-accept-${a.localAddress}")(acceptLoop(a, tls))

  private def loadTls(tls: Tls): Option[Tls.Context] = tls match
    case Tls.Off => None
    case c: Tls.Context => Some(c)
    case f: Tls.Files =>
      val (c, watcher) = Platform.loadTls(f)
      tlsWatchers :+= watcher
      Some(c)

  private def bind(l: Listener): ListeningSocket = l match
    case Listener.Tcp(host, port, backlog, _) => Platform.listenTcp(host, port, queueLength(backlog))
    case Listener.Unix(path, backlog, _) =>
      removeStaleSocket(path)
      val a = Platform.listenUnix(path, queueLength(backlog))
      socketFiles :+= path
      a

  /** The system caps the length at its maximum, so asking for the largest
    * length gets the maximum (on Windows, it is the value that asks for it).
    * The JVM would otherwise use 50, too few when many clients connect at once.
    */
  private def queueLength(backlog: Int): Int =
    if backlog > 0 then backlog else Int.MaxValue

  /** Delete the file at `path` if it is a socket that nobody listens on. */
  private def removeStaleSocket(path: Path): Unit =
    if Files.exists(path, LinkOption.NOFOLLOW_LINKS) then
      val attrs = Files.readAttributes(path, classOf[BasicFileAttributes], LinkOption.NOFOLLOW_LINKS)
      if !attrs.isOther then // regular file, directory or symlink
        throw new BindException(s"$path exists and is not a socket")
      val inUse =
        try
          Platform.connectUnix(path).close()
          true
        catch case _: IOException => false
      if inUse then throw new BindException(s"$path is in use")
      Files.deleteIfExists(path)

  private def closeListeners(): Unit =
    acceptors.foreach(a => try a.close() catch case _: IOException => ())
    tlsWatchers.foreach(w => try w.close() catch case _: Exception => ())
    tlsWatchers = Seq.empty
    socketFiles.foreach(p => try Files.deleteIfExists(p) catch case _: IOException => ())
    socketFiles = Seq.empty

  /** The addresses the server listens on, in the order of `listeners`: an
    * `InetSocketAddress` for TCP (useful when listening on port 0), a
    * `UnixDomainSocketAddress` for Unix domain sockets.
    */
  def boundAddresses: Seq[SocketAddress] = acceptors.map(_.localAddress)

  private def acceptLoop(acceptor: ListeningSocket, tls: Option[Tls.Context]): Unit =
    try
      while !stopping do
        permits.acquire()
        val socket =
          try acceptor.accept()
          catch
            case e: IOException =>
              permits.release()
              if !stopping then
                log.log(System.Logger.Level.WARNING, "error accepting connection", e)
                Thread.sleep(10) // e.g. out of file descriptors; don't spin
              null
        if socket != null then
          val c = Connection(socket, tls, handler, config, watchdog, () => stopping)
          connections.add(c)
          live.incrementAndGet()
          Platform.startThread("httpd-connection"):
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
