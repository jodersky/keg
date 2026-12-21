package keg.main

import keg.model.Request
import keg.model.Response
import keg.model.RawResponse
import keg.model.Data
import keg.model.Accept
import keg.model.Endpoint
import keg.model.EndpointMeta
import keg.model.WsResponse
import keg.main.DispatchTrie.DispatchLookup
import keg.util.Util
import java.util.concurrent.TimeoutException

/** A keg HTTP server, running on keg-httpd.
  *
  * @param endpoints
  *   The list of endpoints to serve.
  * @param handleError
  *   Renders the exceptions that escape an endpoint: `keg.HttpException`s,
  *   thrown by `keg.abort`, by the built-in parameter instances, or by the
  *   request body (413), as well as any other exception, a bug. The server's
  *   own rejections are `HttpException`s too: a request that matches no route
  *   (404) or no method (405), or fails the CSRF or websocket origin check
  *   (403). The server doesn't log exceptions itself: `handleError` decides.
  *   The default, `Server.defaultHandleError`, logs them. Exceptions for a
  *   client that is gone or too slow never reach it.
  * @param port
  *   The port to listen on.
  * @param host
  *   The host to bind to.
  * @param secrets
  *   A list of secrets for signing cookies or sessions (not yet implemented).
  *   The first secret is used for signing and verification, others for
  *   verification.
  * @param sessionMaxAgeSeconds
  *   The maximum age of session cookies in seconds.
  * @param flashMaxAgeSeconds
  *   The maximum age of flash cookies in seconds.
  * @param csrfAllowedOrigins
  *   A set of allowed origins for CSRF protection.
  * @param config
  *   The settings of the HTTP server: limits (e.g. the default maximum size
  *   of request bodies), timeouts, HTTP/2. See `keg.httpd.ServerConfig`.
  */
case class Server(
    val endpoints: Seq[Endpoint],
    handleError: (Request, Throwable) => RawResponse = Server.defaultHandleError,
    listeners: Seq[Listener] = Seq(Listener.Http("::", 8080)),
    debugMode: Boolean = Server.debugFromEnv,
    secrets: Seq[String] = Seq.empty,
    sessionMaxAgeSeconds: Int = 3600,
    flashMaxAgeSeconds: Int =
      60, // flash cookies last for 1 minute, they're consumed on read anyway, so no need to last longer
    csrfAllowedOrigins: Set[String] = Set.empty,
    interceptors: Seq[Interceptor] = Seq.empty,
    debugInterceptors: Seq[Interceptor] = Seq(Reloader),
    config: keg.httpd.ServerConfig = keg.httpd.ServerConfig()
):
  // scribe.info(s"Debug mode: $debugMode")
  // scribe.info(s"Initializing Keg Server with ${endpoints.size} endpoints")

  private val runtimeSecrets: Seq[Array[Byte]] =
    if secrets.nonEmpty then
      secrets.map(Secret.check)
    else if debugMode then
      scribe.warn("No secrets provided for server in debug mode, using random persisted secret.")
      Seq(Secret.check(Secret.persistent()))
    else
      scribe.warn("No secrets provided for server, using random secret. This means that sessions and flash will not be valid across server restarts, and any existing cookies will be invalidated!")
      Seq(Secret.check(Secret.random()))

  private val dispatch = EndpointDispatch()

  private val activeInterceptors =
    if debugMode then interceptors ++ debugInterceptors
    else interceptors

  for endpoint <- activeInterceptors.flatMap(_.endpoints) ++ endpoints do
    dispatch.add(endpoint)

  private val interceptorFn =
    Interceptor.compose(activeInterceptors)

  private def reject(req: Request, code: Int, message: String): RawResponse =
    handleError(req, keg.model.HttpException(code, message))

  // invokes the endpoint, and handleError if needed
  private def invoke(ep: Endpoint, req: Request): RawResponse =
    // Websocket handshakes are checked by their origin instead of the CSRF
    // check: they are GET requests over HTTP/1.1, which it would let through,
    // and CONNECT requests over HTTP/2. Only a request that is a handshake
    // (`isWebsocket`) can open a websocket.
    if req.isWebsocket then
      if !WebAppUtil.checkWebsocketOrigin(req.headers, csrfAllowedOrigins) then
        reject(req, 403, "Cross-origin websocket handshake rejected")
      else run(ep, req)
    else if !WebAppUtil.checkCsrf(req.method, req.headers, csrfAllowedOrigins) then
      reject(req, 403, "CSRF validation failed")
    else run(ep, req)

  private def run(ep: Endpoint, req: Request): RawResponse =
    try ep.invoke(req)
    catch
      // the client is gone, or too slow: nothing to answer. httpd handles
      // them (and doesn't log them as errors).
      case e @ (_: keg.httpd.ConnectionClosedException | _: keg.httpd.StreamResetException |
          _: keg.httpd.IoTimeoutException) =>
        throw e
      case scala.util.control.NonFatal(e) =>
        handleError(req, e)

  private val handlerFunc: Request => RawResponse = (req0: Request) =>
    scribe.debug(s"Received request: ${req0.method} ${req0.path}")
    val sessionData = req0.cookies.get("_session") match
      case None => Map.empty[String, String]
      case Some(cookie) =>
        WebAppUtil.verifyMap(cookie.value, runtimeSecrets)

    val flashData = req0.cookies.get("_flash") match
      case None => Map.empty[String, String]
      case Some(cookie) =>
        WebAppUtil.verifyMap(cookie.value, runtimeSecrets)

    val decodedPathSegments = Util.splitPath(req0.path)

    val accept = if req0.isWebsocket then Accept.Websocket else Accept.Method(req0.method)
    val lookupResult = dispatch.lookup(decodedPathSegments, accept)

    val response0 = lookupResult match
      case None =>
        val req = req0.copy(session = sessionData, flash = flashData)
        if dispatch.matchesPath(decodedPathSegments) then
          reject(req, 405, "Method Not Allowed")
        else
          reject(req, 404, s"No route for ${req0.path}")
      case Some(result) =>
        val req = req0.copy(
          pathParams = result.bindings,
          remainingPathSegments = result.remainingPathSegments,
          session = sessionData,
          flash = flashData
        )
        interceptorFn(req, result.ep, invoke(result.ep, _))

    val response = response0 match
      case simple: keg.model.Response[keg.model.Data] =>
        val extraCookies = collection.mutable.ListBuffer.empty[keg.model.Cookie]

        if simple.session != null then
          if simple.session.nonEmpty then
            extraCookies += keg.model.Cookie(
              name = "_session",
              value = WebAppUtil.signMap(
                simple.session,
                System.currentTimeMillis() / 1000L + sessionMaxAgeSeconds,
                runtimeSecrets.head
              ),
              path = "/",
              httpOnly = true,
              sameSite = "Lax",
              maxAge = sessionMaxAgeSeconds
            )
          else if req0.cookies.contains("_session") then
            extraCookies += keg.model.Cookie(
              name = "_session",
              value = "",
              path = "/",
              maxAge = 0 // delete cookie
            )

        if simple.flash != null then
          if simple.flash.nonEmpty then
            extraCookies += keg.model.Cookie(
              name = "_flash",
              value = WebAppUtil.signMap(
                simple.flash,
                System.currentTimeMillis() / 1000L + flashMaxAgeSeconds,
                runtimeSecrets.head
              ),
              path = "/",
              httpOnly = true,
              sameSite = "Lax",
              maxAge = flashMaxAgeSeconds
            )
          else if req0.cookies.contains("_flash") then
            extraCookies += keg.model.Cookie(
              name = "_flash",
              value = "",
              path = "/",
              maxAge = 0 // delete cookie
            )

        simple.copy(cookies = simple.cookies ++ extraCookies)
      // the session and flash can't be set: they're cookies of a response
      case other: (WsResponse | keg.model.HttpExchangeResponse) =>
        other

    response

  // created on start: HTTPS listeners read their key files
  private lazy val server = keg.httpd.HttpServer(Httpd.handler(handlerFunc), listeners.map(Httpd.listener), config)

  def start(): Unit =
    if activeInterceptors.nonEmpty then
      scribe.debug("Active interceptors: " + activeInterceptors.map(_.toString()).mkString("\n- ", "\n- ", ""))
    else
      scribe.debug("No interceptors active")
    for interceptor <- activeInterceptors do
      interceptor.onStartup(this.endpoints)

    scribe.debug(s"Starting Keg server")
    server.start()

    val listenerInfo = boundListeners.map(_.asUrl).mkString(", ")
    if debugMode then
      scribe.warn(s"Keg server in DEBUG mode listening on $listenerInfo")
    else
      scribe.info(s"Keg server listening on $listenerInfo")

  /** The listeners as bound: the actual addresses and ports (e.g. for port 0). */
  private def boundListeners: Seq[Listener] = Httpd.bound(server, listeners)

  def serverPort() = boundListeners.headOption match
    case Some(Listener.Http(_, port)) => port
    case Some(Listener.Https(_, port, _, _, _)) => port
    case None => throw new Exception("Server is not listening on any ports")

  def awaitTermination(): Unit =
    server.awaitTermination()

  def stop(): Unit =
    scribe.info("stopping keg server")
    server.stop()

  def kill(): Unit =
    scribe.info("killing keg server")
    server.kill()

object Server:

  def debugFromEnv = sys.env.isDefinedAt("KEG_DEBUG") || sys.env.isDefinedAt("DEBUG")

  /** The default `handleError`: responds to a `keg.HttpException` with its
    * message and code, and logs any other exception, responding with
    * "Internal Server Error" (never with the exception's message).
    */
  def defaultHandleError(req: Request, error: Throwable): RawResponse = error match
    case e: keg.model.HttpException =>
      Response(e.message, e.code)
    case e =>
      scribe.error(s"Unhandled exception processing ${req.method} ${req.path}", e)
      Response("Internal Server Error", 500)
