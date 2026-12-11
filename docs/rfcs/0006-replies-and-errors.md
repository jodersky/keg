# RFC 6 - Typed replies and error handling in config traits

status
: proposed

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
`ToResponse` converts to `Reply`. The built-in instances report a bad
parameter with `fail(code, message, ctx): Reply`, which a trait can override,
instead of aborting to a global recovery.

`Result`, `AbortException` and `@keg.error` are removed. Errors that occur
outside of any endpoint are rendered by a `handleError` parameter of the server.
Without recoveries, `Route` has a single subtype, and is replaced by
`Endpoint`.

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
server's single recovery to render. The recovery is a method annotated with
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
   render "Parameter 'id' is invalid" as an HTML page for one and as a JSON
   object for the other, except by inspecting the request or the endpoint in
   the recovery. The recovery also has no access to the `Context`, which may be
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

An instance rejects a request by returning `Left(reply)`, with any reply, e.g.
a redirect to a login page.

### The standard traits

The built-in instances are split in two traits, by the side of the exchange
they handle:

```scala
/** Built-in `FromPath`, `FromRequest` and `FromBody` instances. */
trait StandardFroms extends BaseApi:
  /** The reply for a request rejected by a built-in instance. */
  def fail(code: Int, message: String, ctx: Context): Reply
  ...

/** Raw replies, and the built-in `ToResponse` instances. */
trait RawReplies extends BaseApi:
  type Reply = RawResponse
  def fail(code: Int, message: String, ctx: Context): Reply =
    Response(message, code)
  ...
```

The built-in extractors only need `fail`, so they work with any `Reply`: when
a parameter is invalid they return `Left(fail(400, "...", ctx))`, and the trait
decides how the rejection looks. `fail` is not part of `BaseApi`: a trait that
doesn't use the built-in extractors doesn't need it.

The built-in `ToResponse` instances (`String`, `Array[Byte]`, `Response[A]`,
JSON, ...) produce a `RawResponse`, so they are in `RawReplies`, together with
a default `fail`.

The default `fail` always responds with its message. The built-in extractors'
messages describe the client's own request, e.g. "Parameter 'id' is invalid",
and a client needs them to correct it. Today, they are shown only in debug
mode, and replaced by the status code's reason phrase otherwise. A message may
echo input from the client, so a trait rendering it in HTML must escape it.

### The default trait

`keg.Api`, used by `@keg.get` and friends, combines them:

```scala
trait Api extends StandardFroms with RawReplies with ExtraFroms:
  type Context = Unit
  def wrap(req: Request, next: Context => Reply) = next(())
```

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

3. **Custom error rendering.** The same trait overrides `fail`:

   ```scala
   object app extends keg.Api:
     override def fail(code: Int, message: String, ctx: Context) =
       keg.Response(ujson.Obj("error" -> message), code)
   ```

4. **A context.** A trait sets its `Context`, and builds it in `wrap`. Since
   `keg.Api` fixes the context to `Unit`, the trait mixes in the standard
   traits itself, and keeps the built-in instances and the default `fail`:

   ```scala
   object app extends BaseApi with StandardFroms with RawReplies:
     type Context = Session
     def wrap(req: Request, next: Context => Reply) =
       next(Session.load(req))
   ```

5. **A custom reply.** A trait sets its `Reply`, leaves out `RawReplies`, and
   writes `fail` and its own `ToResponse` instances. This is the only step that
   replaces built-in instances, and it is the purpose of the step: all
   responses go through the trait's type.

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

  def fail(code: Int, message: String, tx: Context) =
    (code, ujson.Obj("error" -> message))

  def wrap(req: keg.Request, next: Context => Reply) =
    val (code, json) = db.transaction: tx =>
      val reply = next(tx)
      if reply._1 >= 400 then tx.rollback()
      reply
    keg.Response(json, code)

  given [A: upickle.default.Writer]: ToResponse[A] with
    def toResponse(value: A, tx: Context) = (200, upickle.default.writeJs(value))
```

### Errors outside of endpoints

Some errors happen before an endpoint is chosen, or escape it:

- requests that match no route (404) or no method (405);
- requests rejected by the CSRF check (403);
- errors reading the request body in the endpoint's own code (413, 400);
- exceptions that escape `wrap` (500).

These are handled by a function passed to the server, which receives the
request and a `ServerError`:

```scala
sealed trait ServerError:
  def code: Int

object ServerError:
  /** The server rejected the request: no route, wrong method, CSRF check,
    * invalid body. The message is safe to show to the client. */
  case class Rejected(code: Int, message: String) extends ServerError

  /** An exception escaped the endpoint. Its message may contain sensitive
    * information: don't include it in the response. */
  case class Uncaught(cause: Throwable) extends ServerError:
    def code = 500

keg.Server(routes, handleError = (req: Request, error: ServerError) => ...)
```

The server chooses the code and message of a `Rejected` error, e.g. 404 for a
path that matches no route, or 413 for a body over the size limit. A handler
that only needs the status uses `error.code`, and matches on the error only
to treat exceptions differently.

The server doesn't log uncaught exceptions itself: `handleError` decides, e.g.
to report them to an external service. The default `handleError` responds with
the message of a `Rejected` error, like the default `fail`. It logs an
`Uncaught` exception, and responds with the reason phrase of its code,
"Internal Server Error", never with the exception's message. A custom
`handleError` that doesn't log them hides uncaught exceptions:

```scala
keg.Server(
  routes,
  handleError = (req, error) =>
    error match
      case ServerError.Uncaught(e) => logger.error("Uncaught exception", e)
      case _ =>
    keg.Response(errorPage(error.code), error.code)
)
```

Errors reading the body in a built-in `FromBody` instance become
`Left(fail(413, ...))` or `Left(fail(400, ...))`, and are rendered by the
trait.

`@keg.error`, `Recovery` and `AbortException` are removed. The macro no longer
throws, and the server passes `ServerError` values to `handleError` directly.
Code that wants to abort an endpoint by throwing can define its own exception
type and catch it in `wrap`.

### Routes

`Route` is a sealed trait with two subtypes, `Endpoint` and `Recovery`, so that
`routes()` can return a recovery among the endpoints. Without `Recovery`, it is
removed: `routes()` returns a `Seq[Endpoint]`, the server takes a
`Seq[Endpoint]`, and interceptors contribute endpoints only.

### Debug mode

Error handling no longer depends on the server's debug mode: messages about the
client's request are always shown, and exception messages never are. Debug
mode keeps its other uses: a secret that persists across restarts when none is
configured, and the debug interceptors, such as the reloader.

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
- `Result.Abort(code, message)` becomes `Left(fail(code, message, ctx))`.
- `Result.Respond(response)` becomes `Left(response)` when `Reply` is
  `RawResponse`.
- A `@keg.error` method becomes the server's `handleError`. Its handling of
  `AbortException` moves to `fail`, or to `wrap` for exceptions thrown by user
  code.
- `Seq[keg.Route]` becomes `Seq[keg.Endpoint]`.

Endpoints using `@keg.get` and the built-in instances are unaffected.

## Alternatives considered

### Keep the global recovery, give it the endpoint

The recovery already receives the `Endpoint`, if any, so it could dispatch on
the endpoint's trait to render errors differently. This keeps the API, but the
recovery has no access to the `Context`, rendering stays untyped, and it does
not let a trait run code around its endpoints (motivation 3).

### One recovery per trait

A per-trait `@app.error` would fix error rendering per trait (motivation 2),
but not motivations 1 and 3. Errors would still travel as exceptions.

### Keep `parseContext`, add a `Reply` type only

A `Reply` type and a `render(reply, ctx): RawResponse` method give symmetry
and per-trait errors, but nothing runs after the endpoint. `wrap` covers both
`parseContext` and `render`, and the rest.

### Keep `Result`

`Result` could remain, with `Respond` holding a `Reply` and `Abort` removed
(it is `Respond(fail(...))`). `Either` is used instead because it is standard,
supports `for` comprehensions, and needs no path-dependent enum: a `Result`
holding a `Reply` would have to be defined inside the trait.

### `fail` in `BaseApi`

Declaring `fail` in `BaseApi` would make every trait able to render a
rejection the same way. But only the built-in extractors call it; a trait with
its own extractors may build its replies differently, and would have to
implement a method it never uses.

### Built-in `ToResponse` instances for any reply

A trait could declare `def fromRaw(response: RawResponse): Reply`, making the
built-in `ToResponse` instances available whatever its `Reply`. But a trait
chooses its own `Reply` so that all its responses go through it, e.g. to apply
a layout; built-in instances bypassing it would defeat the purpose. A bridge
can be added later without breaking existing traits.

### A `Throwable` for all errors

`handleError` could receive a `Throwable` for every error, as the recovery does
today. But a handler would have to know keg's and keg-httpd's internal
exception types to recover the status code, which would make them public API.
Errors that aren't exceptions, such as a path matching no route, would need an
exception invented for them, which is the role of `AbortException` today. And a
handler with a catch-all case would turn every rejection into a 500.

### Separate code, message and cause parameters

`handleError(req, code, message, cause: Option[Throwable])` avoids a new type,
but allows combinations that never occur, such as a 404 with a cause, repeats
the exception's message, and doesn't tell which messages are safe to show.

### Error messages only in debug mode

The defaults could keep hiding messages outside of debug mode, as today. But
`fail` belongs to a trait, which has no access to the server's debug flag:

- `fail` could read the flag from the environment, but then
  `Server(debugMode = true)` and `fail` could disagree.
- The `Request` could carry the flag, but `fail` doesn't receive the request,
  so it would need one more parameter.
- Debug mode could become a global setting, read only from the environment,
  but tests and examples that set it on the server would need another way to
  set it.

Hiding the messages also doesn't protect anything: they describe the client's
own request.
