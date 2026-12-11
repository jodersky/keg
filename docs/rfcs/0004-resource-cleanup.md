# RFC 4 - Exchange-scoped resource cleanup

status
: implemented

## Summary

This RFC proposes a Keg-owned `Scope` on every `Request`. The framework closes
it once the response has been sent, which makes it the single place for
cleanup and after-the-fact logic. The `Request => Response` handler shape stays.
The main alternative, `Exchange => Unit`, was considered and rejected because it
spreads response wrapping and "already committed" handling across all user code.

## Background

Keg is a blocking Scala web framework that runs on virtual threads. An endpoint
pairs a path with a handler `Request => RawResponse`. Interceptors wrap handlers
via `intercept(request, endpoint, next)`. Here `next` is itself a `Request =>
RawResponse`: either the next interceptor in the chain or the endpoint's
handler. A `RawResponse` is a `Response[Data]`, a `WsResponse` or an
`HttpExchangeResponse`. When the handler returns, Keg only holds a description
of the response, and sends it afterwards: it streams the body by calling
`Data.write`, runs the websocket session, or calls the exchange function.

In this RFC, "Response" stands for any of them, and "writing the body" for
sending any of them.

## Motivation

The current design never tells user code that an exchange is finished. As a
result, resources that must live until the body has been streamed can leak. The
gap shows up in four ways:

1. **Cleanup in the handler runs too early.** A handler may create a temp file,
   open a transaction or take a lock, then return a body that streams from it.
   It cannot release that resource in a `finally`, because the `finally` runs
   before streaming starts and would break the body.
2. **Cleanup inside the body is skipped.** Releasing in `Data.write` only
   works if the body gets written. It never does for an error before the body
   starts, a client that disconnects early, or an interceptor or recovery that
   replaces the response (with a 304, a 401, an error page). Anything acquired
   before `Data.write` then leaks.
3. **Interceptors see the wrong lifecycle.** Code after `next` runs before the
   body is streamed. Timing excludes streaming, and a `try/catch` around `next`
   misses streaming errors. The status an interceptor sees may not be the one
   sent, because outer interceptors or the framework's error handling can still
   replace the response.
4. **No outcome is reported.** User code cannot tell whether the exchange
   completed, failed mid-stream or was aborted by the client.

Keg itself hit the first problem with `UploadFormData`, which stores uploaded
files in temporary files. They must outlive the handler, so they were deleted
by a `java.lang.ref.Cleaner` once their `Path` was garbage collected. When that
happens depends on GC pressure, not on the request: a server that allocates
little could keep uploads on disk for a long time.

The same problem exists in gRPC, where a server method returns before its
`StreamObserver` has finished. gRPC solves it with terminal callbacks
(`onComplete` / `onCancel`) and context cancellation. This RFC gives the
framework an equivalent.

## Proposal: a Scope per exchange

The framework creates a `Scope` for each exchange and exposes it as a field on
`Request`. It closes the scope once the response has been sent, or once
handling the exchange failed: after the interceptor chain, the recovery and the
write. Nothing a handler or interceptor does can skip that close.

```scala
final class Scope:
  def defer(action: => Unit): Unit                   // cleanup that doesn't care how the exchange ended
  def onClose(action: Scope.Outcome => Unit): Unit   // after-the-fact logic: metrics, logging, audit
  def close(outcome: Scope.Outcome): Unit            // called by the framework

object Scope:
  enum Outcome:
    case Completed(response: RawResponse)  // the response as sent, fully written
    case Failed(error: Throwable)          // e.g. the client went away, or a recovery threw
```

The server's handler (`keg.main.Httpd.handler`) creates the scope and closes
it. Errors of the endpoint are turned into responses by the recovery inside the
chain, so `chain` only throws when there is nothing left to answer:

```scala
(req, res) =>
  val scope = Scope()
  val request = Request(..., scope = scope)
  val sent =
    try
      val response = chain(request)  // interceptors, endpoint, recovery
      write(response, res)           // body, websocket session or exchange function
      response
    catch case e: Throwable =>
      scope.close(Scope.Outcome.Failed(e))
      throw e
  scope.close(Scope.Outcome.Completed(sent))
```

Interceptors register their after-logic before calling `next`:

```scala
def intercept(req: Request, ep: Endpoint, next: Request => RawResponse) =
  val t0 = now()
  req.scope.onClose(outcome => metrics.record(req.path, outcome, now() - t0))
  next(req)
```

`UploadFormData` registers the deletion of each uploaded file with
`req.scope.defer`, replacing the `Cleaner`.

The scope guarantees:

- Actions run once, in LIFO order, on every path: success, a handler error, a
  write error, a client disconnect, and a body that is never written.
- An exception in one action is logged, and the remaining actions still run.
- Actions can be registered from any thread; the scope uses a lock.
- An action registered on a closed scope runs right away, with the outcome the
  scope was closed with, and a warning is logged.
- The outcome is only passed to `onClose` actions. It is deliberately not
  readable as a property of the scope: code that wants to react to the outcome
  registers an action instead of polling.

`Request` is a case class. Interceptors that `copy` it keep the scope: it is a
reference to one shared, mutable object, so every copy registers on the same
scope.

Whoever builds a `Request` passes it a scope and is responsible for closing it.
The server does so for every request it receives; a test that builds a request
by hand creates a `Scope()` itself, and closes it if it cares about the actions.
The scope is a required field of `Request`, so that building a request always
makes this responsibility visible: a request built outside the server never
silently gets a scope that nobody closes.

`Completed` carries the whole response as sent, after recovery and session
cookies, so the status that was sent can be read from it. A client that went
away is not a case of its own: it is a `Failed` whose error is one of httpd's
`ConnectionClosedException`, `StreamResetException` or `IoTimeoutException`.

**Benefits**

- Responses are values: interceptors inspect, modify or replace them directly.
- "Forgot to respond" or "responded twice" is impossible by type.
- Handlers and interceptors are tested by calling a function and asserting on
  the result.
- Errors can still become a 500 at any point before the body starts streaming.
- The cost is contained: one `Scope` class (about 100 lines with docs), one
  `Outcome` type, and closing the scope in the server's handler.

**Drawbacks**

- Two-phase lifecycle: code after `next` runs before the body is streamed.
  Anything that must happen once the exchange is finished (timing, final status,
  cleanup) has to go into `scope.onClose`.
- A `try/catch` around `next` does not see errors that happen while streaming.
- Nothing stops an interceptor from replacing the scope with `copy`; actions
  registered on the replacement would never run. This is left to convention.
- Actions run on the request's thread before the connection serves its next
  request, so they should be quick.

## Alternatives considered

### Exchange => Unit

The handler receives the exchange and writes status, headers and body itself.
When it returns, the response has been fully written.

Keg keeps this shape available as an escape hatch for single endpoints: an
`HttpExchangeResponse` hands httpd's request and response to a function.

**Pros**

- One-phase lifecycle: cleanup is plain `try/finally` or `Using` in the handler.
- Interceptors time the whole exchange, streaming included, with `try/finally`
  around `next`.
- The exchange knows the status that was actually sent.

**Cons**

- Changing a response in an interceptor means wrapping the exchange and
  intercepting status, headers and the raw output stream. This is the servlet
  response-wrapper problem, often needing buffering.
- A response can be committed anywhere in the handler, so every error-handling
  layer must check "already committed?" before sending a 500.
- Forgetting to respond, or responding twice, is only caught at runtime, and the
  framework needs a default response.
- Testing needs a fake exchange that captures bytes.
- Responses are not values, so they cannot be mapped, wrapped or reused.

#### Comparison with Exchange => Unit

Exchange => Unit wins on lifecycle simplicity (the first three rows). Request =>
Response + Scope wins on everything involving the response itself (the last
five). ✓ marks the easier side.

| Concern | Request => Response + Scope | Exchange => Unit |
| --- | --- | --- |
| Cleanup in handlers | `scope.defer` | plain `try/finally` / `Using` ✓ |
| Timing/metrics in interceptors | `onClose` with `Outcome` | `try/finally` around `next` ✓ |
| Knowing the status that was actually sent | framework passes the sent response in `Outcome` | the exchange knows ✓ |
| Inspecting or modifying a response in an interceptor | trivial: it's a value ✓ | wrap the exchange and intercept status, headers and the output stream (like servlet response wrappers) |
| Error → 500 after the handler has started writing | only after the body starts streaming ✓ | anywhere in the handler; every layer must check "already committed?" |
| Handler forgets to respond, or responds twice | impossible by type ✓ | runtime check, plus a default response |
| Testing a handler | assert on a `Response` value ✓ | fake exchange that captures the bytes |
| Composition (map the body, wrap a `Data`, reuse responses) | ordinary values ✓ | doesn't really exist |

### Continuation-passing

Haskell's WAI moved from `Request -> IO Response` to continuation-passing style
in WAI 3.0, specifically for resource safety. In Scala the shape would be
`Request => (Response => Sent) => Sent`. The handler still builds a `Response`
value, but passes it to `respond`, which returns only after the response has
been fully written.

- **Pros:** `try/finally` around `respond` covers streaming. Interceptors can
  wrap `respond` to inspect or modify the response value, and timing works
  naturally.
- **Cons:** the shape is unfamiliar to handler authors. "Call `respond` exactly
  once" can only be checked at runtime in Scala.

### Others

- **Self-cleaning bodies.** A `Data` that acquires and releases its resource
  inside `write` is correct when everything is acquired there. It cannot
  cover resources the handler acquired before returning, which is the common
  case in the motivation. Kept as a recommended pattern, not as the mechanism.
- **A scope on the body only** (`Response(body: Scope ?=> Data)`). This lets
  acquisition happen before headers are committed. It cannot express a resource
  needed both to choose the status and to stream the body, such as a DB cursor
  that decides 404 vs 200. A context-function field is also re-evaluated each
  time it is applied, which invites double acquisition.
- **Scope as a context parameter** (`Request => Scope ?=> Response`). This is
  equivalent at runtime and gives helpers implicit access. A field on `Request`
  was preferred because `Request` is already tied to the exchange through its
  streamed body.
