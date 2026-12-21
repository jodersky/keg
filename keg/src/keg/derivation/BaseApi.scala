package keg.derivation

import keg.model.Accept
import keg.model.Request

trait BaseApi:

  /** A type representing a "shared" context between all `FromRequest`s.
    * Essentially, this type will be instantiated once per request, by `wrap`,
    * and will then be passed to any `FromRequest` instances.
    *
    * The context type is intended to be used to store data accessed by all
    * endpoints, specifically data which is expensive to compute and likely
    * accessed by many `FromRequest`s per endpoint. Example: user authentication
    * information, or a database transaction.
    *
    * On a logical level, the context type sits between interceptors and
    * individual `FromRequest`.
    */
  type Context

  /** What the endpoints of this config trait produce, before `wrap` renders it
    * into a response. `ToResponse` instances convert an endpoint's return
    * value to a `Reply`, and `FromRequest` instances return one to reject a
    * request.
    */
  type Reply

  /** Run an endpoint: build its context, call `next`, render its reply.
    *
    * `next` extracts the endpoint's parameters, calls the endpoint and
    * converts its return value. `wrap` can do anything around it: open a
    * transaction, catch exceptions, add headers, measure time.
    *
    * `wrap` returns before the response body is written: anything the body
    * needs while it is written must be released with `req.scope.defer`.
    */
  def wrap(req: Request, next: Context => Reply): keg.model.RawResponse

  /** Type class for extracting values from a path segment. */
  trait FromPath[+A]:
    def fromPath(path: String, ctx: Context): Either[Reply, A]

  /** Type class for extracting values from a request.
    *
    * The implementation can either return a value of type A, or a reply which
    * rejects the request. For example, you can use this to validate input or
    * return a 400 response, or perform authentication and redirect if the
    * user is not logged in.
    *
    * A `FromRequest` instance is invoked for every parameter of an `@route`
    * annotated method, in the order of the parameters. The `Context` built by
    * `wrap` is passed to each `FromRequest`, so it can be used to share data
    * between `FromRequest`s without needing to re-parse the same data
    * multiple times.
    *
    * A `FromRequest` extracts a value from the request's metadata (e.g.,
    * headers, query parameters, path, cookies, uri, etc.). An instance that
    * reads the request's body must be a [[FromBody]] instead.
    */
  trait FromRequest[+A]:

    /** Extract a value of type `A` from the request, or reject the request
      * with a reply.
      */
    def fromRequest(req: Request, ctx: Context): Either[Reply, A]

  /** A `FromRequest` that reads the request's body.
    *
    * Since the body is a stream that can be read only once, an endpoint has at
    * most one parameter extracted by a `FromBody` (more are a compile error),
    * and it is extracted after all other parameters, wherever it appears in
    * the parameter list. Parameters that may reject the request, e.g. by
    * checking that the client is logged in, are thus checked before the body
    * is received.
    *
    * The `routes()` macro recognizes an instance by its declared type, so
    * declare it as a `FromBody`: `given FromBody[A] with ...`.
    */
  trait FromBody[+A] extends FromRequest[A]

  /** Type class for converting the return value of an endpoint to a reply. */
  trait ToResponse[-A]:
    def toResponse(value: A, ctx: Context): Reply

  /** An annotation for marking endpoint methods.
    *
    * Each method annotated with this will be turned into a "simple" endpoint by
    * the `routes()` macro, using its path and what it accepts as selector. The macro will
    * generate code to extract the parameters of the method using `FromRequest`
    * instances, and to convert the return value of the method to a response
    * using a `ToResponse` instance.
    *
    * Note that a concrete class extending this trait MUST declare a `path:
    * String` argument as the first argument. This is necessary for the
    * `routes()` macro to work correctly.
    */
  class request(val path: String, val accepts: Seq[Accept]) extends scala.annotation.StaticAnnotation
  class get(path: String) extends request(path, Seq(Accept.Method("GET")))
  class post(path: String) extends request(path, Seq(Accept.Method("POST")))
  class put(path: String) extends request(path, Seq(Accept.Method("PUT")))
  class delete(path: String) extends request(path, Seq(Accept.Method("DELETE")))
  class patch(path: String) extends request(path, Seq(Accept.Method("PATCH")))

  /** An endpoint for websocket handshakes, over HTTP/1.1 or HTTP/2.
    *
    * The endpoint returns a `keg.WsResponse` to accept the websocket, or an
    * ordinary response to refuse it. A path can have a websocket endpoint
    * and a `@get` endpoint at the same time: handshakes go to the first, any
    * other `GET` to the second. A request that isn't a handshake never
    * reaches a websocket endpoint.
    */
  class websocket(path: String) extends request(path, Seq(Accept.Websocket))
