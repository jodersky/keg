package keg.main

import keg.model.{Request, Response, Route, WsResponse, RawResponse}

/** An interceptor is invoked if a request matches a route, but before the
  * route's invoke handler is called. It can modify the request,
  * short-circuit the response, or perform other actions.
  *
  * Interceptors can be used to implement functionality that affects all
  * routes *and* which should be opaque to the route handlers themselves.
  * For example, logging or reporting metrics about requests and responses can
  * be done in an interceptor, without the route handlers needing to be aware
  * of it. However, something like authenticating a request and exposing a user
  * value to the route handler is not a good fit for an interceptor if the
  * route does something with the user value (in that case, a better fit
  * would be to define a custom `FromRequest` which does the authentication)[1].
  *
  * [1]: you *could* do authentication in an interceptor and expose the user
  * value as a `ScopedValue` or `ThreadLocal` to the route handler, but that
  * is more error prone since it hides the explicit dependency on the user value
  * from the route.
  */
trait Interceptor:

  /** Handle intercepting a request to a route.
    *
    * The `next` function represents the next step in the processing chain,
    * which ends up invoking the route's handler. The interceptor can choose
    * to:
    * - call `next` with the (possibly modified) request
    * - return a custom response without calling `next`
    * - call `next` and then modify the response before returning it
    * - perform side effects before or after calling `next`
    *
    * The response returned is only sent after the interceptor returns. To run
    * something once it has been sent, e.g. to measure the whole request,
    * register it on the request's scope: `request.scope.onClose(outcome =>
    * ...)` (see `keg.Scope`).
    */
  def intercept(
    request: Request,
    route: Route,
    next: Request => RawResponse
  ): RawResponse

  /** Additional routes defined by this interceptor. */
  def routes: Seq[Route] = Seq.empty

  /** Hook called when the server starts up. */
  def onStartup(routes: Seq[Route]): Unit = ()

object Interceptor:

  /** Compose interceptors into one function. The first interceptor is the
    * outermost: it runs first on the way in, and last on the way out.
    */
  def compose(
    interceptors: Seq[Interceptor]
  ): (Request, Route, Request => RawResponse) => RawResponse =
    var fn: (Request, Route, Request => RawResponse) => RawResponse = (req, _, invoke) => invoke(req)

    for interceptor <- interceptors.reverse do
      val previousFn = fn
      fn = (request: Request, route: Route, invoke: Request => RawResponse) =>
        interceptor.intercept(request, route, (req: Request) => previousFn(req, route, invoke))

    fn
