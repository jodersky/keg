package keg.main

import keg.model.{Request, RawResponse, Route}

/** A keg HTTP server: runs a handler on keg-httpd, see [[Handler]].
  *
  * `keg.Server(routes, ...)` serves one application; `new keg.Server(handler,
  * ...)` runs any httpd handler, e.g. one that chooses among several
  * applications per request.
  *
  * @param handler
  *   Answers every request, see [[Handler]].
  * @param listeners
  *   The addresses to listen on, with TLS settings for HTTPS. See
  *   `keg.Listener` and `keg.Tls`.
  * @param config
  *   The settings of the HTTP server: limits (e.g. the default maximum size
  *   of request bodies), timeouts, HTTP/2. See `keg.httpd.ServerConfig`.
  */
class Server(
    val handler: (keg.httpd.Request, keg.httpd.Response) => Unit,
    val listeners: Seq[keg.httpd.Listener] = Seq(keg.httpd.Listener.Tcp(port = 8080)),
    val config: keg.httpd.ServerConfig = keg.httpd.ServerConfig()
):
  private lazy val server = keg.httpd.HttpServer(handler, listeners, config)

  /** The same server, with other settings: e.g. to run it on other listeners. */
  def copy(
      handler: (keg.httpd.Request, keg.httpd.Response) => Unit = this.handler,
      listeners: Seq[keg.httpd.Listener] = this.listeners,
      config: keg.httpd.ServerConfig = this.config
  ): Server = new Server(handler, listeners, config)

  def start(): Unit =
    scribe.debug(s"Starting Keg server")
    server.start()
    scribe.info(s"Keg server listening on ${Httpd.urls(server, listeners).mkString(", ")}")

  /** The port of the first TCP listener, as bound (e.g. for port 0). */
  def serverPort(): Int =
    server.boundAddresses.collectFirst { case a: java.net.InetSocketAddress => a.getPort }
      .getOrElse(throw new IllegalStateException("Server is not listening on any TCP port"))

  def awaitTermination(): Unit =
    server.awaitTermination()

  def stop(): Unit =
    scribe.info("stopping keg server")
    server.stop()

  def kill(): Unit =
    scribe.info("killing keg server")
    server.kill()

object Server:

  /** A server for one application: `keg.Handler(routes, ...)` with the
    * application settings, see [[Handler]] for their meaning.
    */
  def apply(
      routes: Seq[Route],
      handleError: (Request, Throwable) => RawResponse = Handler.defaultHandleError,
      listeners: Seq[keg.httpd.Listener] = Seq(keg.httpd.Listener.Tcp(port = 8080)),
      debugMode: Boolean = Handler.debugFromEnv,
      secrets: Seq[String] = Seq.empty,
      sessionMaxAgeSeconds: Int = 3600,
      flashMaxAgeSeconds: Int = 60,
      csrfAllowedOrigins: Set[String] = Set.empty,
      interceptors: Seq[Interceptor] = Seq.empty,
      debugInterceptors: Seq[Interceptor] = Seq(Reloader),
      config: keg.httpd.ServerConfig = keg.httpd.ServerConfig()
  ): Server =
    new Server(
      Handler(
        routes, handleError, debugMode, secrets, sessionMaxAgeSeconds, flashMaxAgeSeconds,
        csrfAllowedOrigins, interceptors, debugInterceptors
      ),
      listeners,
      config
    )
