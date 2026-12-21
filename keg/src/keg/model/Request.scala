package keg.model

import keg.util.MultiDict
import keg.httpd.DataRate
import scala.concurrent.duration.Duration

/** A HTTP request.
  * @param method
  *   The HTTP method (e.g. GET, POST, etc), as sent by the client. A websocket
  *   handshake is a GET over HTTP/1.1, and a CONNECT over HTTP/2: see
  *   `isWebsocket`.
  * @param uri
  *   The full request URI, including query string.
  * @param headers
  *   The request headers. Lookups ignore the case of names.
  * @param pathParams
  *   The path parameters extracted from the URL. For example, for a route
  *   `/users/:id`, the path parameter `id` would be extracted here.
  * @param remainingPathSegments
  *   The remaining path segments not matched by the endpoint path. This is only
  *   relevant for wildcard routes (e.g. `/files/...`).
  * @param cookies
  *   The cookies sent with the request.
  * @param session
  *   The session data associated with the request. This is typically stored in
  *   a signed cookie which persists across requests.
  * @param flash
  *   The flash data associated with the request. Flash data is accessible only
  *   in the current request, and will automatically be cleared in the next
  *   request. It is typically used for one-time messages (e.g. success or error
  *   messages after a redirect)..
  * @param body
  *   Opens the request body as a stream, with the given limits (or the
  *   server's, see [[BodyOptions]]). The body can be opened once: opening it
  *   again throws an `IllegalStateException`. Reading more than the maximum
  *   size throws a `keg.HttpException` with code 413 (right away if the
  *   request declares a larger content length), and a malformed body one with
  *   code 400.
  *
  *   The body need not be read, but if you do open it you should also close
  *   it (e.g. try-with-resource) as with any stream.
  *
  *   An interceptor can replace it, e.g. to decompress the body:
  *   `request.copy(body = options => GZIPInputStream(request.body(options)))`.
  *   It is then up to the replacement to apply the options to what it
  *   produces: the server only limits what it reads from the client.
  * @param scope
  *   The lifetime of the request: actions registered with `scope.defer` or
  *   `scope.onClose` run once the request is done, after its response has
  *   been sent. See [[Scope]]. The server creates and closes it; whoever
  *   builds a request by hand (e.g. in a test) must close it themselves.
  * @param isWebsocket
  *   Whether the request is a websocket handshake, over HTTP/1.1 or HTTP/2.
  *   Handshakes are routed to the endpoints that list `WEBSOCKET` among their
  *   methods (e.g. with `@keg.websocket`).
  */
case class Request(
    // exchange: HttpServerExchange,
    method: String,
    target: String, // the raw request target (e.g. "/path?query=string"), before URL decoding
    headers: keg.httpd.Headers,
    pathParams: Map[String, String],
    remainingPathSegments: collection.IndexedSeq[String],
    cookies: Map[String, Cookie],
    session: Map[String, String],
    flash: Map[String, String],
    body: BodyOptions => java.io.InputStream,
    remoteIp: java.net.InetAddress,
    clientCertificate: Option[ClientCertificate],
    scope: Scope,
    isWebsocket: Boolean = false
):

  private val qi = target.indexOf('?')

  val path: String =
    val raw = if qi == -1 then target else target.substring(0, qi)
    java.net.URLDecoder.decode(raw, "UTF-8")

  val queryString: String =
    if qi == -1 then "" else target.substring(qi + 1)

  val params: MultiDict[String] =
    if qi == -1 then MultiDict.empty
    else keg.util.Util.decodeQueryString(queryString)

  /** Consumes the request body and returns it as a String, in the given
    * charset. Opens the body, see `body`.
    */
  def text(options: BodyOptions = BodyOptions(), charset: String = "UTF-8"): String =
    new String(bytes(options), charset)

  /** Consumes the request body and returns it as a byte array. Opens the
    * body, see `body`.
    */
  def bytes(options: BodyOptions = BodyOptions()): Array[Byte] =
    val in = body(options)
    try in.readAllBytes()
    finally in.close()

/** Limits on reading a request body. Each option falls back to the server's
  * default if unset.
  *
  * @param maxSize the maximum size of the body, in bytes
  * @param timeout the deadline for reading the whole body, counted from when it
  *   is opened; `Duration.Inf` for none
  * @param minRate the minimum rate at which the client must send the body;
  *   `DataRate.Off` for none
  */
case class BodyOptions(
    maxSize: Long | Null = null,
    timeout: Duration | Null = null,
    minRate: DataRate | Null = null
)
