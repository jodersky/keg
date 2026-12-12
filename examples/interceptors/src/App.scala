package app

// An *interceptor* is a component that sits between the server and your
// endpoint handlers. It is called for every request that matches an endpoint,
// and can:
// - perform side effects before or after calling the handler, or once the
//   response has been sent (e.g. logging)
// - modify the request before passing it to the handler
// - modify the response before returning it to the client
// - short-circuit the request and return a response directly (e.g. auth checks)
//
// Interceptors are a good fit for cross-cutting concerns that are *opaque* to
// the endpoint handlers — things they don't need to know about, such as
// logging, metrics or compression. For concerns that the handler *does* need to
// know about (e.g. the currently logged-in user), prefer a custom `FromRequest`
// instance instead.

// #### Logging
//
// The simplest kind of interceptor just runs side effects around the handler.
// Here we print a line for every request, once it is done.
//
// The handler only *describes* the response: the server sends it after `next`
// has returned. To see how a request really ended, and how long it took
// including sending the response, register an action on the request's scope
// with `onClose`. It runs once the response has been sent, or once handling the
// request failed (e.g. the client went away), and is told which. (Use
// `scope.defer` instead for cleanup that doesn't care how the request ended.)
//snippet:start
object LoggingInterceptor extends keg.Interceptor:
  def intercept(
    request: keg.Request,
    endpoint: keg.Endpoint,
    next: keg.Request => keg.RawResponse
  ): keg.RawResponse =
    val start = System.nanoTime()
    request.scope.onClose: outcome =>
      val ms = (System.nanoTime() - start) / 1_000_000
      val result = outcome match
        case keg.Scope.Outcome.Completed(r: keg.Response[?]) => r.status.toString
        case keg.Scope.Outcome.Completed(_) => "websocket or exchange"
        case keg.Scope.Outcome.Failed(e) => s"failed: $e"
      println(s"${request.method} ${request.path}: $result in $ms ms")
    next(request)
//snippet:end

// #### Request/response modification
//
// Interceptors can also transform the request before it reaches the handler, or
// wrap the response on the way back out. The following interceptor adds
// transparent gzip compression: it decompresses a gzip-encoded request body
// (if present) and compresses the response body when the client signals that it
// accepts gzip encoding.
//snippet:start
import java.util.zip.{GZIPInputStream, GZIPOutputStream}

object GzipInterceptor extends keg.Interceptor:
  def intercept(
    request: keg.Request,
    endpoint: keg.Endpoint,
    next: keg.Request => keg.RawResponse
  ): keg.RawResponse =
    // Decompress request body if Content-Encoding: gzip. The server limits
    // what the client sends; the decompressed body must be limited here: a
    // small body could expand without bound.
    val req =
      if request.headers.get("content-encoding").exists(_.equalsIgnoreCase("gzip")) then
        request.copy(body = options =>
          val in = GZIPInputStream(request.body(options))
          options.maxSize match
            case max: Long => Bounded(in, max)
            case null => in
        )
      else
        request

    val response = next(req)

    // Compress response if client accepts gzip
    val clientAcceptsGzip = request.headers
      .getAll("accept-encoding")
      .flatMap(_.split(','))
      .map(_.trim.toLowerCase)
      .exists(_ == "gzip")

    if !clientAcceptsGzip then response
    else
      response match
        case resp: keg.Response[keg.model.Data] =>
          val originalData = resp.data
          val compressedData = new keg.model.Data:
            def write(out: java.io.OutputStream): Unit =
              val gz = GZIPOutputStream(out)
              originalData.write(gz)
              gz.finish()
            def headers: Seq[(String, String)] = originalData.headers
            def contentLength: Option[Long] = None
          resp.copy(
            data = compressedData,
            headers = resp.headers :+ ("Content-Encoding" -> "gzip")
          )
        case other => other // websockets, exchanges

/** Fails, with 413, once more than `max` bytes have been read. */
class Bounded(in: java.io.InputStream, max: Long) extends java.io.FilterInputStream(in):
  private var count = 0L
  private def counted(n: Int): Int =
    if n > 0 then count += n
    if count > max then throw keg.HttpException(413, s"Request body exceeds $max bytes")
    n
  override def read(): Int =
    val b = super.read()
    counted(if b >= 0 then 1 else 0)
    b
  override def read(buf: Array[Byte], off: Int, len: Int): Int =
    counted(super.read(buf, off, len))
//snippet:end

// #### Short-circuiting
//
// An interceptor can also return a response *without* calling `next`, which
// completely bypasses the handler. This is useful for things like access
// control. The example below rejects any request that doesn't carry a specific
// header:
//snippet:start
case class ApiKeyInterceptor(validKey: String) extends keg.Interceptor:
  def intercept(
    request: keg.Request,
    endpoint: keg.Endpoint,
    next: keg.Request => keg.RawResponse
  ): keg.RawResponse =
    request.headers.get("x-api-key") match
      case Some(key) if key == validKey =>
        next(request)
      case _ =>
        keg.Response("Unauthorized", 401)
//snippet:end

// #### Using interceptors
//
// Interceptors are passed to `keg.Server` via the `interceptors` parameter.
// They are applied in order, so the first interceptor in the list is the
// outermost one (it runs first on the way in and last on the way out).
//snippet:start
@keg.get("/hello")
def hello(req: keg.Request) =
  s"hello, ${req.headers.getOrElse("x-name", "world")}!\n"

val routes = keg.routes()

@main
def main() =
  val server = keg.Server(
    routes,
    interceptors = Seq(
      LoggingInterceptor,
      GzipInterceptor,
      ApiKeyInterceptor("secret")
    )
  )
  server.start()
//snippet:end
/* usage snippet
$ curl "http://localhost:8080/hello" -H "x-api-key: secret" -H "x-name: alice"
hello, alice!
*/
/* usage snippet
$ curl "http://localhost:8080/hello" -i
HTTP/1.1 401 Unauthorized
...
Unauthorized
*/
/* usage snippet
$ curl "http://localhost:8080/hello" --compressed -H "x-api-key: secret"
hello, world!
*/
