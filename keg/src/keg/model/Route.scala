package keg.model

/** A route represents a function that is called in response to an HTTP
  * request.
  *
  * The function of a route is passed the request and should return a
  * response. An exception thrown by the function is handled by the server's
  * `handleError`: a `keg.HttpException` is an error to report to the client,
  * any other exception a bug.
  *
  * The `meta` field contains metadata about the route, such as the source
  * file and line number where the route was defined. This is used when
  * reporting errors or exceptions that occur during route invocation, to
  * help the developer identify the source of the problem.
  *
  * A route is one of the core building blocks of a Keg web application,
  * serving as the main interface between the user-level annotated code and the
  * main routing layer. While you can build routes manually, it is more
  * common to use the annotations (e.g. `@get`, `@post` etc) in conjunction with
  * the `keg.routes()` macro to define routes in a more concise and
  * user-friendly way.
  *
  * @param path The path, with parameters (e.g. `/users/:id`) and a trailing
  *   wildcard segment.
  * @param accepts The requests the route accepts, see [[Accept]].
  * @param invoke The function that is called when the route is invoked.
  * @param meta Metadata about the route, such as the source file and line
  *   number where the route was defined.
  */
case class Route(path: String, accepts: Iterable[Accept], invoke: Request => RawResponse, meta: RouteMeta)

object Route:
  def apply(path: String, accepts: Iterable[Accept] = Seq(Accept.Method("GET")), invoke: Request => RawResponse)(using pos: keg.util.Pos): Route =
    Route(path, accepts, invoke, RouteMeta())

case class RouteMeta(
  file: String,
  line: Int,
  column: Int,
  function: String
):
  override def toString: String =
    s"$function ($file:$line:$column)"

object RouteMeta:
  def apply()(using pos: keg.util.Pos): RouteMeta =
    RouteMeta(
      file = pos.file,
      line = pos.line,
      column = pos.column,
      function = pos.function
    )

/** A kind of request that a route accepts. */
enum Accept:
  /** Requests with an HTTP method, as sent by the client (e.g. `GET`). */
  case Method(method: String)
  /** Websocket handshakes, over HTTP/1.1 (a `GET`) or HTTP/2 (a `CONNECT`). */
  case Websocket
  /** Requests with any HTTP method, but not websocket handshakes. */
  case AnyMethod
