package keg.main

import keg.model.Request
import keg.model.Response
import keg.model.RawResponse
import keg.model.Data
import keg.model.Endpoint
import keg.model.Recovery
import keg.model.EndpointMeta
import keg.model.WsResponse
import keg.model.Recovery
import keg.main.DispatchTrie.DispatchLookup
import keg.util.Util
import java.util.concurrent.TimeoutException

case class AbortException(val code: Int, val message: String) extends Exception(message)

def abort(code: Int, message: String = ""): Nothing =
  throw new AbortException(code, message)

/** A keg HTTP server, running on keg-httpd.
  *
  * @param endpoints
  *   The list of endpoints to serve.
  * @param handleNotFound
  *   A function to handle requests that do not match any endpoint.
  * @param handleMethodNotAllowed
  *   A function to handle requests that match an endpoint path but not the
  *   method.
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
    val endpoints: Seq[keg.model.Route],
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
  private var recovery: Recovery = Server.defaultRecovery(debugMode)
  private var recoverySet: Boolean = false

  private val activeInterceptors =
    if debugMode then interceptors ++ debugInterceptors
    else interceptors

  for endpoint <- activeInterceptors.flatMap(_.endpoints) ++ endpoints do
    endpoint match
      case r: Recovery =>
        if recoverySet then
          throw new Exception("Duplicate recovery")
        else
          recovery = r
          recoverySet = true
      case ep: Endpoint =>
        dispatch.add(ep)
  end for

  private val interceptorFn =
    Interceptor.compose(activeInterceptors)

  // invokes the endpoint and recovery if needed
  private def invoke(ep: Endpoint, req: Request): RawResponse =
    try
      if !WebAppUtil.checkCsrf(req.method, req.headers, csrfAllowedOrigins) then
        throw AbortException(403, "CSRF validation failed")
      ep.invoke(req) match
        // Checked here rather than in checkCsrf, so that only requests that are
        // actually upgraded pay for it. The websocket handler has not run yet.
        case _: WsResponse if !WebAppUtil.checkWebsocketOrigin(req.headers, csrfAllowedOrigins) =>
          throw AbortException(403, "Cross-origin websocket handshake rejected")
        case response => response
    catch
      // the client is gone, or too slow: nothing to answer. httpd handles
      // them (and doesn't log them as errors).
      case e @ (_: keg.httpd.ConnectionClosedException | _: keg.httpd.StreamResetException |
          _: keg.httpd.IoTimeoutException) =>
        throw e
      // the client's fault, any client can cause them: answered like an abort
      case e: keg.httpd.PayloadTooLargeException =>
        recovery.invoke(req, AbortException(413, s"Request body exceeds the maximum size of ${e.limit} bytes"), Some(ep))
      case e: keg.httpd.MalformedRequestException =>
        recovery.invoke(req, AbortException(400, s"Malformed request body: ${e.getMessage}"), Some(ep))
      case scala.util.control.NonFatal(e) =>
        recovery.invoke(req, e, Some(ep))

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

    val lookupResult = dispatch.lookup(decodedPathSegments, req0.method)

    val response0 = lookupResult match
      case None => recovery.invoke(
        req0.copy(session = sessionData, flash = flashData),
        new AbortException(404, "endpoint not found"),
        None
      )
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
      interceptor.onStartup(this.endpoints.collect({
        case ep: Endpoint => ep
      }))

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

  private val StandardReasonPhrases = Map(
    100 -> "Continue",
    101 -> "Switching Protocols",
    102 -> "Processing",
    200 -> "OK",
    201 -> "Created",
    202 -> "Accepted",
    203 -> "Non-Authoritative Information",
    204 -> "No Content",
    205 -> "Reset Content",
    206 -> "Partial Content",
    207 -> "Multi-Status",
    208 -> "Already Reported",
    226 -> "IM Used",
    300 -> "Multiple Choices",
    301 -> "Moved Permanently",
    302 -> "Found",
    303 -> "See Other",
    304 -> "Not Modified",
    305 -> "Use Proxy",
    307 -> "Temporary Redirect",
    308 -> "Permanent Redirect",
    400 -> "Bad Request",
    401 -> "Unauthorized",
    402 -> "Payment Required",
    403 -> "Forbidden",
    404 -> "Not Found",
    405 -> "Method Not Allowed",
    406 -> "Not Acceptable",
    407 -> "Proxy Authentication Required",
    408 -> "Request Timeout",
    409 -> "Conflict",
    410 -> "Gone",
    411 -> "Length Required",
    412 -> "Precondition Failed",
    413 -> "Payload Too Large",
    414 -> "Request-URI Too Long",
    415 -> "Unsupported Media Type",
    416 -> "Requested Range Not Satisfiable",
    417 -> "Expectation Failed",
    418 -> "I'm a teapot",
    421 -> "Misdirected Request",
    422 -> "Unprocessable Entity",
    423 -> "Locked",
    424 -> "Failed Dependency",
    425 -> "Too Early",
    426 -> "Upgrade Required",
    428 -> "Precondition Required",
    429 -> "Too Many Requests",
    431 -> "Request Header Fields Too Large",
    451 -> "Unavailable For Legal Reasons",
    500 -> "Internal Server Error",
    501 -> "Not Implemented",
    502 -> "Bad Gateway",
    503 -> "Service Unavailable",
    504 -> "Gateway Timeout",
    505 -> "HTTP Version Not Supported",
    506 -> "Variant Also Negotiates",
    507 -> "Insufficient Storage",
    508 -> "Loop Detected",
    510 -> "Not Extended",
    511 -> "Network Authentication Required"
  )

  def debugFromEnv = sys.env.isDefinedAt("KEG_DEBUG") || sys.env.isDefinedAt("DEBUG")

  def defaultRecovery(debugMode: Boolean): Recovery =
    // in debug mode, we also display the error to the user, in non-debug mode
    // we just log it and return a generic message
    Recovery(
      (req, err, ep) => err match
        case AbortException(code, message) =>
          if debugMode then
            Response(message, code)
          else
            Response(
              StandardReasonPhrases.getOrElse(code, "unknown"),
              code
            )
        case _ =>
          scribe.error(s"Unhandled exception processing ${req.method} ${req.path}", err)
          if debugMode then
            Response(err.toString, 500)
          else
            Response("Internal server error", 500)
    )
