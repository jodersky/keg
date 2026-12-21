# RFC 7 - Endpoint method matching, and websockets

status
: implemented

## Overview

This RFC reworks what an endpoint matches on at its path. Today an endpoint
lists the HTTP methods it accepts as strings, with `"*"`, or an empty list,
for any method. Instead, an endpoint lists what it accepts with a new type,
`Accept`:

- `Accept.Method(m)`: requests with the HTTP method `m`;
- `Accept.AnyMethod`: requests with any HTTP method;
- `Accept.Websocket`: websocket handshakes, over HTTP/1.1 or HTTP/2.

The server's dispatch matches requests against these. Websocket handshakes
become a kind of request of their own, instead of a `GET` that an endpoint
has to tell apart from other `GET`s. A new annotation, `@websocket(path)`,
is `@request(path, Seq(Accept.Websocket))`. A path can have a page and a
websocket side by side, without either endpoint inspecting the request.
`Request.method` reports the method the client sent, and a new
`Request.isWebsocket` tells whether a request is a handshake.

## Context

### How keg matches requests

An endpoint pairs a path and a list of HTTP methods with a function `Request
=> RawResponse`. Endpoints are usually written with the annotations `@get`,
`@post`, `@put`, `@delete`, `@patch` or `@request(path, methods)`, and
collected with `keg.routes()`. The server keeps them in one route table,
keyed by path and then by method name. An endpoint with no methods, or the
method `"*"`, accepts any method. A request that matches a path but none of
its methods is answered 405, and one that matches no path 404. Both
rejections, like the exceptions that escape an endpoint, are rendered by the
server's `handleError`.

### How keg serves websockets

A websocket is a kind of response: an endpoint opens one by returning a
`WsResponse`, which holds the function that runs the session once the
handshake has completed. The endpoint can also return an ordinary `Response`,
for example to refuse an unauthorized client before the upgrade:

```scala
@keg.get("/chat")
def chat(token: String): keg.RawResponse =
  if !valid(token) then keg.Response("Unauthorized", status = 401)
  else keg.WsResponse: conn => ...
```

A handshake isn't a method of its own. Over HTTP/1.1, it is a `GET` request
with the headers `Upgrade: websocket` and `Sec-WebSocket-Key`. Over HTTP/2,
it is a `CONNECT` request with the pseudo-header `:protocol: websocket` (RFC
8441), which `Request.headers` doesn't include. So that websocket endpoints
can be `@get` endpoints whatever the version, keg presents HTTP/2 handshakes
to the application as `GET` requests: `Request.method` is `"GET"`.

Before running an endpoint, the server rejects a cross-origin websocket
handshake with a 403, unless the origin is in `csrfAllowedOrigins`.

## Problems

1. **Endpoints can't accept websockets as such.** Methods are the only thing
   an endpoint matches on, and a handshake is a `GET` or a `CONNECT`
   depending on the HTTP version. To serve a page and a websocket at one
   path, an endpoint would need to accept `GET` and `CONNECT`, and tell
   handshakes apart from other requests by what marks them in each version:
   the `Upgrade` header over HTTP/1.1, the `:protocol` pseudo-header over
   HTTP/2. It can't do the latter, since `:protocol` isn't visible to it.
   keg works around this by relabelling HTTP/2 handshakes as `GET`, which
   leaves each such endpoint to check headers itself, and to choose between
   a page and a `WsResponse` in its body. Serving a page and a websocket at
   one URL is common: for example, a GraphQL service often answers queries
   over HTTP and subscriptions over a websocket at the same `/graphql`.

2. **A websocket endpoint is called for plain requests.** A `GET` without
   upgrade headers matches a websocket endpoint like any other. Interceptors
   run, the endpoint's parameters are extracted, and the endpoint is called.
   Only when its `WsResponse` is served is the request found not to be a
   handshake. httpd then answers it with an empty 400 itself: neither
   `handleError` nor the interceptors see that response. The websocket
   session doesn't run, but whatever the endpoint does before returning,
   such as checking credentials, is wasted.

3. **The request doesn't say what the client sent.** Over HTTP/2,
   `Request.method` is `"GET"` for a `CONNECT` request. Interceptors that log
   or measure requests, and endpoints that look at the method, see a method
   the client never sent.

4. **An endpoint doesn't say what it accepts.** Whether an endpoint serves
   websockets is known only from what it returns, at runtime. Listing or
   documenting an application's routes can't tell websockets apart from
   pages, and a catch-all endpoint, such as a fallback page, is handed
   handshakes it never meant to accept. Accepting any method is spelled with
   the string `"*"`, or an empty list: a convention that every reader of
   `methods`, such as an interceptor, has to know.

## Goals and non-goals

Goals:

- An endpoint declares what it accepts with a type, rather than with
  conventions on method names.
- A websocket handshake is one kind of request, whatever the HTTP version.
- A path can have a websocket endpoint alongside endpoints for other
  methods, `GET` included, without either inspecting the request.
- A request that isn't a handshake never reaches a websocket endpoint, and
  is rejected like any other request that the path doesn't accept.
- `Request.method` is the method the client sent, and an application can tell
  a handshake from other requests regardless of the HTTP version.
- An endpoint can still refuse a handshake with an ordinary response.

Non-goals:

- Changing path matching: paths, parameters and wildcards are matched as
  today.
- Changing the websocket API itself: `WsResponse`, `WsConnection`,
  `Ws.Settings` and the session's threading are unchanged.
- Validating or normalizing method names. A method stays a string, as the
  client sends it.
- Changing the origin check. It applies to the same requests as today, the
  handshakes.
- Other upgrades, such as HTTP/1.1 to HTTP/2 (`h2c`). keg-httpd doesn't
  support them.

## Existing solutions

### In keg today

An application has two ways to serve a page and a websocket at related
URLs:

- **Separate paths**, e.g. `/chat` and `/chat/ws`. This works, but the URL
  of the websocket is dictated by the framework.
- **One `@get` endpoint that checks the request**, returning a page or a
  `WsResponse` depending on its headers. It can't look for `Upgrade`, which
  HTTP/2 handshakes don't have, so it has to rely on a header that both
  versions send, such as `Sec-WebSocket-Version`. This serves both at one
  path, but every such endpoint repeats a check that is easy to get wrong,
  and the routing decision is hidden in its body.

Neither avoids problems 2 to 4.

### In other frameworks

Frameworks fall into three groups:

- **An ordinary route, and the endpoint checks the handshake.** In axum, a
  websocket handler is an ordinary route that takes a `WebSocketUpgrade`
  extractor. The extractor rejects a request that isn't a handshake, with a
  400, before the handler runs. Rejections don't fall through to other
  routes, so a page and a websocket at one path need a single handler that
  serves both. axum shows HTTP/2 handshakes to the application as `CONNECT`
  requests: its documentation recommends registering websocket routes with
  `any`, so that they match both `GET` (HTTP/1.1) and `CONNECT` (HTTP/2).
  This is keg's current model, with the check made before the endpoint runs.
- **A `GET` route that requires the handshake.** In Rocket, a websocket
  handler is an ordinary `#[get(...)]` route that takes a `WebSocket` request
  guard. For a request that isn't a handshake, the guard forwards with a 400,
  and Rocket tries the next route that matches. Since routes are tried in
  order of rank, a page can share the websocket's path, with a lower rank.
  This relies on routing that falls through from one route to the next.
- **A kind of route of its own.** In Werkzeug, the router under Flask, a rule
  has a `websocket` flag: websocket rules match only websocket requests, and
  other rules only HTTP requests. A path can have rules of both kinds, and a
  request of the other kind gets a `WebsocketMismatch` error, a 400. Flask
  itself can't serve websockets, since WSGI can't, but extensions such as
  Flask-Sock register their routes with this flag. Quart, the asynchronous
  version of Flask, has `@app.websocket(path)` next to `@app.route(path)`,
  and an HTTP request to a path with only a websocket route gets a 400.
  cask, which keg derives from, has a `@websocket` annotation and routes a
  request with an `Upgrade: websocket` header under the pseudo-method
  `"websocket"`. Since cask lowercases request methods, a request whose
  method is `WEBSOCKET` also reaches its websocket routes.

keg's route table doesn't fall through to another route when one fails, so
the second model doesn't fit it. This RFC takes the third, and generalizes
it: what an endpoint accepts is a type of its own, of which websocket
handshakes are one case, and no request method can produce that case. Like
axum, it reports the method of HTTP/2 handshakes as `CONNECT`.

## Proposed solution

### What an endpoint accepts

An endpoint declares the requests it accepts with a new enum, instead of a
list of method names:

```scala
enum Accept:
  case Method(method: String)
  case Websocket
  case AnyMethod

case class Endpoint(path: String, accepts: Iterable[Accept], invoke: Request => RawResponse, meta: EndpointMeta)
```

- `Method(m)` accepts requests with the HTTP method `m`: `GET`, `POST`, or
  any other, such as WebDAV's `PROPFIND`.
- `Websocket` accepts websocket handshakes.
- `AnyMethod` accepts requests with any HTTP method, but not handshakes.

An endpoint lists any number of them. An endpoint that accepts a page and its
websocket lists `Seq(Accept.Method("GET"), Accept.Websocket)`, and a
catch-all that also accepts websockets `Seq(Accept.AnyMethod,
Accept.Websocket)`.

`Accept` is exported as `keg.Accept`. The companion's `apply` keeps its
default, `Seq(Accept.Method("GET"))`, so `keg.Endpoint("/x", invoke = ...)`
is unchanged.

### Dispatch

The route table stores the endpoints of a path by what they accept. For each
request, the server decides what it is:

- a websocket handshake, if it is a `GET` with an `Upgrade` header that lists
  `websocket` and a `Sec-WebSocket-Key` header (HTTP/1.1), or a `CONNECT`
  with `:protocol: websocket` (HTTP/2);
- otherwise, a request with its HTTP method.

A handshake goes to the endpoint that accepts `Websocket`. Any other request
goes to the endpoint that accepts its method, or else to the endpoint that
accepts `AnyMethod`. A request with no endpoint is answered 405, or 404 if
the path has no endpoints at all. So:

- A path can have a `GET` endpoint and a websocket endpoint at the same time.
  A handshake goes to the websocket endpoint, any other `GET` to the `GET`
  endpoint.
- A handshake to a path that has endpoints, but none for websockets, is
  answered 405. So is any other request to a path that has only a websocket
  endpoint, without running the endpoint.
- `AnyMethod` doesn't match handshakes. A catch-all, such as a fallback page
  or a tree of static files, doesn't accept websockets by accident.
- No method name is reserved. A request whose method is literally
  `WEBSOCKET` or `*` is an ordinary HTTP method, and can't reach a websocket
  endpoint, or an endpoint that accepts only `AnyMethod` by its name.

### Annotations

`@request(path, accepts)` takes a `Seq[Accept]`, and `@get`, `@post`, `@put`,
`@delete` and `@patch` accept their method. A new annotation accepts
websocket handshakes:

```scala
class websocket(path: String) extends request(path, Seq(Accept.Websocket))
```

It is exported as `keg.websocket`. An endpoint annotated with it returns a
`RawResponse` like any other endpoint: a `WsResponse` to accept the
websocket, or a `Response` to refuse it.

```scala
@keg.websocket("/chat")
def chat(token: String): keg.RawResponse =
  if !valid(token) then keg.Response("Unauthorized", status = 401)
  else keg.WsResponse: conn => ...
```

### The request

`Request.method` is the method the client sent: `GET` for HTTP/1.1
handshakes, `CONNECT` for HTTP/2 ones. A new field `Request.isWebsocket`
tells whether the request is a handshake, independently of the HTTP version.

### Origin check

The origin of every request routed as a websocket handshake is checked as
today, before the endpoint runs, against the request's host and
`csrfAllowedOrigins`. Handshakes are checked by their origin only, as today:
the CSRF check, which lets `GET` requests through, doesn't apply to them,
also now that HTTP/2 handshakes are `CONNECT` requests.

### Examples

A page and its websocket at one URL:

```scala
@keg.get("/chat")
def page(): keg.Response[String] = keg.Response(chatHtml, headers = Seq("content-type" -> "text/html"))

@keg.websocket("/chat")
def socket(): keg.WsResponse = keg.WsResponse: conn => ...
```

A page that opens `new WebSocket(location.href.replace(/^http/, "ws"))`
reaches the second endpoint, and a browser that opens `/chat` the first.

An endpoint built by hand that accepts any method, and websockets:

```scala
keg.Endpoint("/proxy/*", Seq(keg.Accept.AnyMethod, keg.Accept.Websocket), forward)
```

An interceptor that counts websocket sessions apart from other requests:

```scala
object Metrics extends keg.Interceptor:
  def intercept(req: keg.Request, endpoint: keg.Endpoint, next: keg.Request => keg.RawResponse) =
    if req.isWebsocket then websockets.increment() else requests.increment()
    next(req)
```

## Alternatives considered

### A sealed `Endpoint` with a websocket subtype

`Endpoint` could be a sealed trait with an HTTP and a websocket subtype.
Every part of keg that handles endpoints would then handle two kinds: route
lookup, interceptors, and the endpoints that interceptors contribute. The
websocket subtype would still carry a `Request => RawResponse`, since an
endpoint must be able to refuse a handshake with an ordinary response. It
would carry the same data as the HTTP subtype under a different type, which
`Accept.Websocket` expresses at no cost.

### Separate route tables for websockets

Websocket routes could live in a route table of their own. This is what
`Accept.Websocket` already does within one table, with the same wildcard and
parameter rules for both kinds. A second table would duplicate that
machinery.

### Allowing only one of `GET` and websockets per path

A handshake is a `GET` on a resource, so a path could be required to have
either a `GET` endpoint or a websocket endpoint, not both. An endpoint can
serve both today, by checking the request and returning either a page or a
`WsResponse`. Forbidding both on one path would take an extra rule in route
registration, with its own cases for wildcards. It would remove a common
pattern without making anything simpler.

### `WEBSOCKET` as a method name

Handshakes could be routed under the method name `"WEBSOCKET"`, as cask
does, keeping methods as strings. A client can send any token as a method,
`WEBSOCKET` included, so the server would need a rule to keep such a request
away from websocket endpoints. The same holds for `"*"`, which is also a
valid method token. Cases of `Accept` of their own for handshakes and for
any method make these requests ordinary HTTP methods, with no special case.

### Reserved names in `Endpoint.methods`

`Endpoint.methods` could stay a list of strings, with two reserved names:
`"WEBSOCKET"` for handshakes and `"*"` for any method. The route table would
translate them into keys of its own, so that a request whose method is one of
these names stays an ordinary HTTP method. Code that builds endpoints with
methods would keep compiling. But the reserved names would be conventions
that every reader of `methods`, such as an interceptor, has to know, and
nothing would tell a misspelled `"WEBSOCKETS"` from a method. `Accept` makes
the kinds of request part of the type.

### One kind of request per endpoint

`Endpoint` could hold a single value instead of a list: methods, websockets,
any method, or anything. Every combination would then need a case of its
own, such as "any method or websockets", and "`GET` or websockets" couldn't
be expressed at all. A list of `Accept` expresses every combination with
three cases.

### Method names as plain strings

`Accept` could be a union type, `String | Accept.Websocket.type |
Accept.AnyMethod.type`, with methods as plain strings: `Seq("GET",
Accept.Websocket)`. Lists of method names would conform to it, so most code
that builds endpoints would keep compiling. An enum states the kinds of
request in one place, and pattern matches name each of them, at the cost of
writing `Accept.Method("GET")` for a method.

### Methods that also match handshakes

`AnyMethod`, or `Method("GET")`, could match handshakes too, as they do
today, where a handshake is a `GET`. A catch-all endpoint would then be
called for handshakes it never meant to accept, and a page couldn't share
its path with a websocket. An endpoint that accepts both lists both.

## Impact

### Applications

The change is breaking for endpoints built by hand with methods, and for
websocket endpoints:

- An endpoint built by hand lists `Accept`s instead of method names:
  `Seq("POST")` becomes `Seq(Accept.Method("POST"))`, and a named argument
  `methods = ...` becomes `accepts = ...`.
- An endpoint with no methods, or `"*"`, lists `Accept.AnyMethod`, and adds
  `Accept.Websocket` if it accepts websockets.
- `@request(path, methods = Seq("GET", ...))` becomes `@request(path,
  accepts = Seq(Accept.Method("GET"), ...))`.
- A websocket endpoint annotated `@get` is annotated `@websocket` instead,
  and one built by hand lists `Accept.Websocket` instead of `"GET"`. Left as
  it is, it still compiles, but a handshake to it is answered 405, and a
  plain `GET` gets the empty 400 of a websocket response to a request that
  isn't a handshake.
- Code that reads `Endpoint.methods`, such as an interceptor, reads
  `Endpoint.accepts`.
- Code that compares `Request.method` with `"GET"` to recognize handshakes
  uses `Request.isWebsocket`. Interceptors that report methods see `CONNECT`
  for HTTP/2 handshakes.

Endpoints written with `@get`, `@post`, `@put`, `@delete` or `@patch`, or
built with the default method, are unaffected.

### keg

- `Endpoint.methods` becomes `Endpoint.accepts`, and the route table is keyed
  by `Accept`.
- `Request` gains `isWebsocket`.
- The server no longer relabels HTTP/2 handshakes as `GET`.
- `@request` takes a `Seq[Accept]`, and the annotations gain `@websocket`.
- The reloader's `/__dev_ws` endpoint accepts `Accept.Websocket`.
- The `TimingInterceptor` of keg-contrib labels handshakes with the method
  `WEBSOCKET`.
- The websocket examples, the examples that build endpoints by hand, and the
  README are updated.

keg-httpd is unchanged.

### Security

The origin check covers the same requests as before. Fewer endpoints are
exposed to handshakes: only those that accept `Accept.Websocket`, rather than
every `GET` endpoint and every catch-all.

### Performance

Routing decides whether a request is a handshake from headers that httpd
has already parsed. The cost is negligible.
