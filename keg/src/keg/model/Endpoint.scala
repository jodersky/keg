package keg.model

/** An endpoint represents a function that is called in response to an HTTP
  * request.
  *
  * The function of an endpoint is passed the request and should return a
  * response. An exception thrown by the function is handled by the server's
  * `handleError`: a `keg.HttpException` is an error to report to the client,
  * any other exception a bug.
  *
  * The `meta` field contains metadata about the endpoint, such as the source
  * file and line number where the endpoint was defined. This is used when
  * reporting errors or exceptions that occur during endpoint invocation, to
  * help the developer identify the source of the problem.
  *
  * An endpoint is one of the core building blocks of a Keg web application,
  * serving as the main interface between the user-level annotated code and the
  * main routing layer. While you can build endpoints manually, it is more
  * common to use the annotations (e.g. `@get`, `@post` etc) in conjunction with
  * the `keg.routes()` macro to define endpoints in a more concise and
  * user-friendly way.
  *
  * @param path The path, with parameters (e.g. `/users/:id`) and a trailing
  *   wildcard segment.
  * @param accepts The requests the endpoint accepts, see [[Accept]].
  * @param invoke The function that is called when the endpoint is invoked.
  * @param meta Metadata about the endpoint, such as the source file and line
  *   number where the endpoint was defined.
  */
case class Endpoint(path: String, accepts: Iterable[Accept], invoke: Request => RawResponse, meta: EndpointMeta)

object Endpoint:
  def apply(path: String, accepts: Iterable[Accept] = Seq(Accept.Method("GET")), invoke: Request => RawResponse)(using pos: keg.util.Pos): Endpoint =
    Endpoint(path, accepts, invoke, EndpointMeta())

case class EndpointMeta(
  file: String,
  line: Int,
  column: Int,
  function: String
):
  override def toString: String =
    s"$function ($file:$line:$column)"

object EndpointMeta:
  def apply()(using pos: keg.util.Pos): EndpointMeta =
    EndpointMeta(
      file = pos.file,
      line = pos.line,
      column = pos.column,
      function = pos.function
    )

/** A kind of request that an endpoint accepts. */
enum Accept:
  /** Requests with an HTTP method, as sent by the client (e.g. `GET`). */
  case Method(method: String)
  /** Websocket handshakes, over HTTP/1.1 (a `GET`) or HTTP/2 (a `CONNECT`). */
  case Websocket
  /** Requests with any HTTP method, but not websocket handshakes. */
  case AnyMethod
