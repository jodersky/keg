# RFC 6 - Typed replies and error handling in config traits

status
: implemented

## Summary

This RFC proposes that a config trait (an object extending `keg.derivation.BaseApi`)
controls the whole life of its endpoints' requests, not only the extraction of
parameters. A trait gets:

- a `Reply` type: what its endpoints produce before it is rendered to a
  `RawResponse`, the response-side counterpart of `Context`;
- `wrap(req, next: Context => Reply): RawResponse`, which replaces
  `parseContext`: it builds the context, runs the endpoint and renders the
  reply.

`FromPath`, `FromRequest` and `FromBody` return `Either[Reply, A]`, and
`ToResponse` converts to `Reply`.

Errors are reported with one public exception, `keg.HttpException(code,
message)`, which `keg.abort` throws. The built-in instances throw it for an
invalid parameter, and keg throws it for its own rejections, e.g. a path with
no route or a body over the size limit. Exceptions from keg-httpd don't reach
user code. Exceptions that escape an endpoint are rendered by a `handleError`
parameter of the server.

`Result`, `AbortException` and `@keg.error` are removed. Without recoveries,
`Route` has a single subtype, and is replaced by `Endpoint`.

Keg works out of the box, and lets users adopt its advanced features
incrementally. This is one of its core tenets, and the proposal keeps it: the
default `keg.Api` keeps today's behaviour, and each step from it towards a
custom `Context` or `Reply` changes only what that step needs.

## Background

The `routes()` macro turns each annotated method into an endpoint. The
annotation's config trait supplies the type class instances:

```scala
trait BaseApi:
  type Context
  def parseContext(request: Request): Context

  trait FromPath[+A]:
    def fromPath(path: String, ctx: Context): Result[A]
  trait FromRequest[+A]:
    def fromRequest(req: Request, ctx: Context): Result[A]
  trait FromBody[+A] extends FromRequest[A]
  trait ToResponse[-A]:
    def toResponse(value: A, ctx: Context): RawResponse
```

`Result[A]` is `Continue(value)`, `Abort(code, message)` or
`Respond(response)`. For each request, the generated code calls
`parseContext`, extracts the parameters, calls the method and converts its
return value with `ToResponse`. When an instance returns `Abort`, the generated
code throws an `AbortException`, which the server catches and hands to the
server's single recovery to render. Endpoints can throw it too, with
`keg.abort(code, message)`. The recovery is a method annotated with
`@keg.error`, passed to the server among the routes, or a default one.

The default config trait, `keg.Api`, has `type Context = Unit`, and mixes in
`StandardFroms`, which holds the built-in instances.

## Motivation

1. **Requests and responses are not symmetric.** A trait chooses the type of
   what its parameters are extracted from (`Context`), but not of what its
   endpoints produce: every `ToResponse` must produce a `RawResponse`. Anything
   common to all responses of a trait, such as an HTML layout, a JSON envelope
   or headers, has to be applied in every instance or in an interceptor, which
   is server-wide and sees only raw bytes.

2. **Errors are rendered globally.** A bad parameter becomes an `Abort`, then
   an exception, then a call to the one recovery of the server. An
   application with an HTML site and a JSON API under the same server cannot
   render an invalid parameter as an HTML page for one and as a JSON object
   for the other, except by inspecting the request or the endpoint in the
   recovery. The recovery also has no access to the `Context`, which may be
   needed to render the error (the user's language, for instance).

3. **Nothing runs around an endpoint.** `parseContext` runs before the
   endpoint, but nothing in the trait runs after it. A trait cannot hold a
   database transaction in its context and commit it when the endpoint
   succeeds, roll it back when it fails, or time its endpoints. `Scope.onClose`
   runs only after the response has been sent, which is too late to change the
   response.

4. **The recovery is passed as a route.** `@keg.error` marks a method that is
   collected by `routes()` like an endpoint, but isn't one. Two recoveries are
   detected only when the server starts ("Duplicate recovery").

5. **keg-httpd's exceptions leak.** Reading a body over the size limit throws
   `keg.httpd.PayloadTooLargeException`, which the built-in instances, the
   recovery and any endpoint reading the body itself have to know about.

## Proposal

### The base trait

```scala
trait BaseApi:
  /** Built once per request, and passed to all instances. */
  type Context

  /** What this trait's endpoints produce, before rendering. */
  type Reply

  /** Run an endpoint: build its context, call `next`, render its reply. */
  def wrap(req: Request, next: Context => Reply): RawResponse

  trait FromPath[+A]:
    def fromPath(path: String, ctx: Context): Either[Reply, A]
  trait FromRequest[+A]:
    def fromRequest(req: Request, ctx: Context): Either[Reply, A]
  trait FromBody[+A] extends FromRequest[A]
  trait ToResponse[-A]:
    def toResponse(value: A, ctx: Context): Reply
```

`wrap` builds a `Context` from the request and renders the endpoint's `Reply`
into the response: they are what goes into an endpoint and what comes out of
it.

`wrap` is the only place a trait turns a `Reply` into a `RawResponse`. Since
it receives the endpoint as a function, `next`, it can do anything around it:
open a transaction, catch exceptions, add headers, measure time.

An instance rejects a request by returning `Left(reply)`, with any reply of
its trait, e.g. a redirect to a login page.

### HttpException

```scala
class HttpException(val code: Int, val message: String = <reason phrase>)
    extends Exception(message)

def abort(code: Int, message: String = <reason phrase>): Nothing =
  throw HttpException(code, message)
```

An `HttpException` is an error to report to the client, with its status code.
Its message is meant for the client, and is shown to it by default; the
message defaults to the code's reason phrase, e.g. "Not Found". A message may
echo input from the client, so a handler rendering it in HTML must escape it.

It is thrown by:

- endpoints, with `keg.abort(404)` or `keg.abort(400, "x must be positive")`;
- the built-in instances, for an invalid parameter, e.g. `HttpException(400,
  "Invalid integer in path")` or `HttpException(400, "Invalid JSON: ...")`;
- the request's body helpers (`req.text`, `req.bytes`, `req.body`), for a body
  over the size limit (413). The stream `req.body` returns is wrapped by keg,
  so it throws the `HttpException` too, while the endpoint reads it;
- the server, for a request that matches no route (404), a path that matches
  but not for the request's method (405), the CSRF check (403), or a
  malformed request (400).

The only keg-httpd exceptions left in user code are those for a client that
is gone or too slow (connection closed, stream reset, timeout). They pass
through it unchanged: there is no one left to respond to, so the server
catches them before `handleError`, and drops the exchange.

### The standard traits

The built-in instances are split in two traits, by the side of the exchange
they handle:

```scala
/** Built-in `FromPath`, `FromRequest` and `FromBody` instances. */
trait StandardFroms extends BaseApi

/** Raw replies, and the built-in `ToResponse` instances. */
trait RawReplies extends BaseApi:
  type Reply = RawResponse
```

The built-in extractors reject a request by throwing an `HttpException`, so
they work with any `Reply`: they never return a `Left`. The built-in
`ToResponse` instances (`String`, `Array[Byte]`, `Response[A]`, JSON, ...)
produce a `RawResponse`, so they are in `RawReplies`.

### The default trait

`keg.Api`, used by `@keg.get` and friends, combines them:

```scala
trait Api extends StandardFroms with RawReplies with ExtraFroms:
  type Context = Unit
  def wrap(req: Request, next: Context => Reply) = next(())
```

### Errors outside of the trait

An exception that escapes `wrap`, `HttpException` or not, and the server's own
rejections, are rendered by a function passed to the server:

```scala
keg.Server(routes, handleError = (req: Request, error: Throwable) => ...)
```

The default `handleError`:

- responds to an `HttpException` with its message and code;
- logs any other exception, and responds with "Internal Server Error" and a
  500, never with the exception's message, which may contain sensitive
  information.

The server doesn't log exceptions itself: `handleError` decides, e.g. to
report them to an external service. A custom `handleError` handles
`HttpException` first, and treats the rest as bugs:

```scala
keg.Server(
  routes,
  handleError = (req, error) =>
    error match
      case e: keg.HttpException =>
        keg.Response(errorPage(e.code, e.message), e.code)
      case e =>
        logger.error("Uncaught exception", e)
        keg.Response(errorPage(500, "Internal Server Error"), 500)
)
```

`handleError` should not throw: its exceptions reach keg-httpd, which closes
the connection.

### Handling errors, step by step

From the simplest to the most specific, an application handles errors by:

1. **Returning a response with a status code** from the endpoint, e.g.
   `keg.Response("no such user", 404)`.
2. **Aborting** with `keg.abort(404)`, from anywhere in the endpoint's code,
   e.g. halfway through it or in a callback. The endpoint's result type is
   unaffected.
3. **A custom `handleError`**, which renders all errors of the server,
   including the built-in instances' and the server's own rejections.
4. **Catching errors in a trait's `wrap`**, for the endpoints of that trait
   only, e.g. to render them as JSON for an API, and as HTML for the rest of
   the site:

   ```scala
   object api extends keg.Api:
     override def wrap(req: Request, next: Context => Reply) =
       try next(())
       catch case e: keg.HttpException =>
         keg.Response(ujson.Obj("error" -> e.message), e.code)
   ```

5. **A trait's own instances returning `Left(reply)`**, typically through a
   helper of the trait building its error replies, e.g. `fail(401, "Not
   logged in")`, or with a reply that is no error, such as a redirect.

### Incremental use

Keg works out of the box, and lets users adopt advanced features one at a time,
as they need them. This is one of keg's core tenets, and this proposal keeps
it. An application starts with the default trait and the built-in instances,
and each further step adds only what it needs. The steps are:

1. **Built-in instances only.** Endpoints use `@keg.get`, `@keg.post`, ...
   Nothing to write.

2. **Instances for external types.** A trait extending `keg.Api` holds givens
   for types whose companion objects can't be changed:

   ```scala
   object app extends keg.Api:
     given FromRequest[Pagination] with ...
   ```

3. **Code around endpoints.** The same trait overrides `wrap`, e.g. to render
   errors, as above, or to time its endpoints.

4. **A context.** A trait sets its `Context`, and builds it in `wrap`. Since
   `keg.Api` fixes the context to `Unit`, the trait mixes in the standard
   traits itself, and keeps the built-in instances:

   ```scala
   object app extends BaseApi with StandardFroms with RawReplies:
     type Context = Session
     def wrap(req: Request, next: Context => Reply) =
       next(Session.load(req))
   ```

   The context is built once per request, and all the trait's instances read
   it: work that several parameters depend on, such as loading the session, is
   done once.

5. **A custom reply.** A trait sets its `Reply`, leaves out `RawReplies`, and
   writes its own `ToResponse` instances. This is the only step that replaces
   built-in instances, and it is the purpose of the step: all responses go
   through the trait's type.

The extractors (`StandardFroms`) are available at every step.

### Generated code

For an endpoint

```scala
@app.get("/users/:id")
def user(id: Int, session: Session, data: ujson.Value): User = ...
```

the macro generates the equivalent of

```scala
(req: Request) =>
  app.wrap(req, ctx =>
    val reply =
      for
        id      <- fromPath[Int].fromPath(segment, ctx)
        session <- fromRequest[Session].fromRequest(req, ctx)
        data    <- fromRequest[ujson.Value].fromRequest(req, ctx) // FromBody: last
      yield toResponse[User].toResponse(user(id, session, data), ctx)
    reply.merge
  )
```

The ordering rules of RFC 5 are unchanged.

### Example

A JSON API that runs every endpoint in a transaction, renders errors as JSON,
and rolls the transaction back on any error:

```scala
object api extends keg.derivation.BaseApi with keg.derivation.StandardFroms:
  type Context = db.Transaction
  type Reply = (Int, ujson.Value)

  def fail(code: Int, message: String): Reply =
    (code, ujson.Obj("error" -> message))

  def wrap(req: keg.Request, next: Context => Reply) =
    val (code, json) =
      try
        db.transaction: tx =>
          val reply = next(tx)
          if reply._1 >= 400 then tx.rollback()
          reply
      catch case e: keg.HttpException => fail(e.code, e.message)
    keg.Response(json, code)

  given FromRequest[User] with
    def fromRequest(req: keg.Request, tx: Context) =
      Users.forToken(req, tx).toRight(fail(401, "Not logged in"))

  given [A: upickle.default.Writer]: ToResponse[A] with
    def toResponse(value: A, tx: Context) = (200, upickle.default.writeJs(value))
```

### Routes

`Route` is a sealed trait with two subtypes, `Endpoint` and `Recovery`, so that
`routes()` can return a recovery among the endpoints. Without `Recovery`, it is
removed: `routes()` returns a `Seq[Endpoint]`, the server takes a
`Seq[Endpoint]`, and interceptors contribute endpoints only.

### Debug mode

Error handling no longer depends on the server's debug mode: the messages of
`HttpException`s are always shown, and the messages of other exceptions never
are. Debug mode keeps its other uses: a secret that persists across restarts
when none is configured, and the debug interceptors, such as the reloader.

### Interceptors

Interceptors and `wrap` both run code around an endpoint, but at different
levels. An interceptor is server-wide, runs before routing, and sees a
`Request` and a `RawResponse`. `wrap` is per trait, runs after routing, and
sees the trait's `Context` and `Reply`. Interceptors are unchanged.

### Streaming responses

`wrap` returns once the endpoint has produced its `RawResponse`, before the
response body is written. Anything the body needs while it is written, such as
a database cursor, must be released with `req.scope.defer` instead of in
`wrap` (see RFC 4).

### Migration

- A trait with a `parseContext` mixes in `RawReplies`, and replaces
  `parseContext` with `def wrap(req, next) = next(parseContext(req))`.
- `Result.Continue(a)` becomes `Right(a)`.
- `Result.Abort(code, message)` becomes `keg.abort(code, message)`, or a
  `Left` with a reply of the trait.
- `Result.Respond(response)` becomes `Left(response)` when `Reply` is
  `RawResponse`.
- A `@keg.error` method becomes the server's `handleError`, or a `wrap` that
  catches `HttpException` for the endpoints of one trait.
- `AbortException` becomes `HttpException`.
- Code catching `keg.httpd.PayloadTooLargeException` catches an
  `HttpException` with code 413.
- `Seq[keg.Route]` becomes `Seq[keg.Endpoint]`.

Endpoints using `@keg.get`, `keg.abort` and the built-in instances are
unaffected.

## Alternatives considered

### Keep the global recovery, give it the endpoint

The recovery already receives the `Endpoint`, if any, so it could dispatch on
the endpoint's trait to render errors differently. This keeps the API, but the
recovery has no access to the `Context`, rendering stays untyped, and it does
not let a trait run code around its endpoints (motivation 3).

### One recovery per trait

A per-trait `@app.error` would fix error rendering per trait (motivation 2),
but not motivations 1 and 3. `wrap` gives the same per-trait handling, with a
`try`.

### Keep `parseContext`, add a `Reply` type only

A `Reply` type and a `render(reply, ctx): RawResponse` method give symmetry
and per-trait errors, but nothing runs after the endpoint. `wrap` covers both
`parseContext` and `render`, and the rest.

### Keep `Result`

`Result` could remain, with `Respond` holding a `Reply` and `Abort` removed.
`Either` is used instead because it is standard, supports `for`
comprehensions, and needs no path-dependent enum: a `Result` holding a `Reply`
would have to be defined inside the trait.

### Built-in instances return `Left(fail(...))`

The built-in instances could reject with a reply, built by an overridable
`fail(code, message, ctx): Reply` of the trait, instead of throwing. Errors
would then never travel as exceptions. But endpoints still need to abort: an
endpoint that finds no user halfway through would have to `return` a response,
which needs a declared result type, wrapping its other results in a response,
and doesn't work from inside a callback. With an exception for endpoints, a
second mechanism for the built-in instances adds a concept, `fail`, without
handling more cases than catching the exception in `wrap`.

### No `HttpException`, only responses

Removing `keg.abort` altogether, and returning responses with a status code,
makes errors visible in the endpoints' types. It is clumsy for quick
applications, for the reasons above, and keg's own rejections would still need
a way to reach `handleError`.

### A dedicated error type for `handleError`

`handleError` could receive a sealed `ServerError`, with a case for rejections
(code and message) and one for uncaught exceptions, instead of a `Throwable`.
It tells which messages are safe to show without a type test. But a rejection
is exactly an `HttpException`, which users throw themselves with `keg.abort`,
so the type would only rename it.

### Separate code, message and cause parameters

`handleError(req, code, message, cause: Option[Throwable])` allows
combinations that never occur, such as a 404 with a cause, and repeats the
exception's message.

### Error messages only in debug mode

The defaults could keep hiding the messages of `HttpException`s outside of
debug mode, as today. But a `wrap` catching them has no access to the server's
debug flag, and hiding the messages doesn't protect anything: they are meant
for the client, and describe its own request.
