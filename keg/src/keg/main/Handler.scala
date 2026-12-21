package keg.main

import keg.model.Request
import keg.model.Response
import keg.model.RawResponse
import keg.model.Data
import keg.model.Accept
import keg.model.Route
import keg.model.RouteMeta
import keg.model.WsResponse
import keg.main.DispatchTrie.DispatchLookup
import keg.util.Util
import java.util.concurrent.TimeoutException

/** A keg application: answers requests with its routes. An httpd handler,
  * which a [[Server]] runs, or any `keg.httpd.HttpServer`, alone or chosen
  * per request among other handlers (e.g. by host, to serve several sites).
  *
  * A handler owns no resources: creating one adds its routes to its route
  * table and settles its secrets, nothing more.
  *
  * @param routes
  *   The routes to serve.
  * @param handleError
  *   Renders the exceptions that escape a route: `keg.HttpException`s,
  *   thrown by `keg.abort`, by the built-in parameter instances, or by the
  *   request body (413), as well as any other exception, a bug. The
  *   handler's own rejections are `HttpException`s too: a request that
  *   matches no route (404) or no method (405), or fails the CSRF or
  *   websocket origin check (403). The handler doesn't log exceptions itself:
  *   `handleError` decides. The default, `Handler.defaultHandleError`, logs
  *   them. Exceptions for a client that is gone or too slow never reach it.
  * @param debugMode
  *   Adds the `debugInterceptors` (by default, the reloader), and persists a
  *   random secret if none is given. Defaults to whether the environment
  *   variable `KEG_DEBUG` or `DEBUG` is set.
  * @param secrets
  *   Secrets for signing session and flash cookies. The first secret is used
  *   for signing and verification, others for verification. Applications
  *   that share a server should have different secrets, so that one doesn't
  *   accept the cookies of another.
  * @param sessionMaxAgeSeconds
  *   The maximum age of session cookies in seconds.
  * @param flashMaxAgeSeconds
  *   The maximum age of flash cookies in seconds.
  * @param csrfAllowedOrigins
  *   A set of allowed origins for CSRF protection.
  * @param interceptors
  *   Run around every route, the first outermost, see `keg.Interceptor`.
  * @param debugInterceptors
  *   Interceptors added in debug mode.
  */
class Handler(
    val routes: Seq[Route],
    handleError: (Request, Throwable) => RawResponse = Handler.defaultHandleError,
    debugMode: Boolean = Handler.debugFromEnv,
    secrets: Seq[String] = Seq.empty,
    sessionMaxAgeSeconds: Int = 3600,
    flashMaxAgeSeconds: Int =
      60, // flash cookies last for 1 minute, they're consumed on read anyway, so no need to last longer
    csrfAllowedOrigins: Set[String] = Set.empty,
    interceptors: Seq[Interceptor] = Seq.empty,
    debugInterceptors: Seq[Interceptor] = Seq(Reloader)
) extends ((keg.httpd.Request, keg.httpd.Response) => Unit):
  private val runtimeSecrets: Seq[Array[Byte]] =
    if secrets.nonEmpty then
      secrets.map(Secret.check)
    else if debugMode then
      scribe.warn("No secrets provided for the application in debug mode, using random persisted secret.")
      Seq(Secret.check(Secret.persistent()))
    else
      scribe.warn("No secrets provided for the application, using random secret. This means that sessions and flash will not be valid across server restarts, and any existing cookies will be invalidated!")
      Seq(Secret.check(Secret.random()))

  private val dispatch = RouteDispatch()

  private val activeInterceptors =
    if debugMode then interceptors ++ debugInterceptors
    else interceptors

  for route <- activeInterceptors.flatMap(_.routes) ++ routes do
    dispatch.add(route)

  private val interceptorFn =
    Interceptor.compose(activeInterceptors)

  private def reject(req: Request, code: Int, message: String): RawResponse =
    handleError(req, keg.model.HttpException(code, message))

  // invokes the route, and handleError if needed
  private def invoke(ep: Route, req: Request): RawResponse =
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

  private def run(ep: Route, req: Request): RawResponse =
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

  if debugMode then scribe.warn("Keg handler in DEBUG mode")
  if activeInterceptors.nonEmpty then
    scribe.debug("Active interceptors: " + activeInterceptors.map(_.toString()).mkString("\n- ", "\n- ", ""))

  private val httpdHandler = Httpd.handler(handlerFunc)

  def apply(req: keg.httpd.Request, res: keg.httpd.Response): Unit = httpdHandler(req, res)

object Handler:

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
