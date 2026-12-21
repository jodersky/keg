# RFC 8 - Handlers: several applications on one server

status
: implemented

## Overview

This RFC splits `keg.Server` into two parts:

- `keg.Handler`: the application. It is built from routes and the settings
  that go with them, such as `handleError`, interceptors and secrets.
- `keg.Server`: the hosting. It holds the listeners, the httpd configuration
  and the lifecycle.

A handler is an httpd handler, a function `(keg.httpd.Request,
keg.httpd.Response) => Unit`, and a server runs one. Several applications can
share a server, and its ports, through a handler that chooses, per request,
which of them answers: for example by host, to serve several sites under
different domains, or by content type, to serve gRPC alongside a keg
application.

`Server` stays the way to run a single application. `keg.Server(routes, ...)`
keeps its current signature, as shorthand for a server running
`keg.Handler(routes, ...)`. keg-httpd is unchanged.

## Context

### How keg-httpd runs an application

keg-httpd's contract with its application is one function, called for every
request:

```scala
class HttpServer(handler: (Request, Response) => Unit, listeners: Seq[Listener], config: ServerConfig)
```

The function reads the request and writes the response. httpd owns the
sockets, TLS, the protocols (HTTP/1.1 and HTTP/2, with trailers) and the
lifecycle: `start`, `stop`, `kill` and `awaitTermination`.

### What keg.Server does

`keg.Server` does two jobs:

- From its routes and settings, it builds the function that answers requests:
  CSRF and websocket origin checks, session and flash cookies, route lookup,
  interceptors and `handleError`.
- It owns an `HttpServer` with its `listeners` (httpd's `keg.Listener`, with
  TLS settings for HTTPS) and `config`: it starts and stops it, and reports
  the addresses it listens on.

There is one route trie per `Server`, and so one per set of ports. The
function it builds is private: only the `Server` that builds it can run it.
Interceptors have no lifecycle: an interceptor is `intercept`, and the routes
it adds.

`Server` is a case class. Programs, tests mostly, use `copy` to run an
application on other listeners, e.g. `server.copy(listeners =
Seq(keg.Listener.Tcp("::1", 0)))`.

## Problems

1. **Separate sites can't share ports.** A process that serves several sites,
   each under its own domain, on the same ports, cannot do so today. Their
   routes share one trie, so two sites that both have `/` or `/login` clash.
   They also share one set of secrets, one `handleError` and one set of
   interceptors. Running one `keg.Server` per site isn't a workaround: they
   would have to listen on different ports. TLS is ready for it: a listener
   can serve a certificate per domain, chosen by the name the client asks for
   (see `keg.Tls.Files`).

2. **Other protocols can't share a server with keg.** A gRPC service should
   be able to share the server, and its ports, with a keg application. gRPC
   isn't routed by keg's trie, and keg-httpd already provides what it needs
   from the server: HTTP/2 and trailers. But a keg application can't be
   combined with another httpd handler, because only its `Server` can run it.

3. **A keg application can't run on another server.** A program that creates
   its own `keg.httpd.HttpServer`, e.g. to share it with other handlers or to
   control its lifecycle, can't serve a keg application on it.

## Goals and non-goals

Goals:

- A keg application is a value of its own, an httpd handler, that any httpd
  server can run.
- Several applications, each with its own routes and settings, can share a
  server and its ports.
- Handlers that aren't keg applications, such as gRPC, can share a server
  with keg applications.
- The simple case is unchanged: `keg.Server(routes, ...)` and
  `server.copy(listeners = ...)` compile and behave as before.

Non-goals:

- A built-in dispatcher: choosing a handler (by host, content type, or
  anything else) is a few lines of code, which the program writes.
- gRPC itself.
- Hosts as part of routes.
- State shared between applications, such as a session for several sites.
- Changes to keg-httpd.

## Existing solutions

### In keg today

- **A reverse proxy** in front of several keg processes, each on its own
  port, routes by host. This works, but adds a process and a configuration
  outside the application for something it could do itself, and can't put
  gRPC and keg on the same port of the same process.
- **One application that checks the host** in its routes, or in an
  interceptor. The routes of all sites still share one trie, so they can't
  have the same paths, and all sites share their settings.

### In other frameworks

- **Go's `net/http`**: an application is an `http.Handler`, and handlers
  compose: a program can pass a request on to another handler. `ServeMux`
  patterns can include a host (`example.com/path`). gRPC-Go's server is an
  `http.Handler` too, so it can share a server with other handlers, chosen
  by the request's protocol and `content-type`.
- **axum and tonic** (Rust) are built on tower services. An axum router is a
  service, and so are tonic's gRPC services. They are commonly served on one
  port by a service that chooses between them by `content-type`.
- **Werkzeug and Flask** (Python): an application is a WSGI callable.
  Werkzeug's `DispatcherMiddleware` combines applications by path prefix.
  Flask can match hosts within one application, with `host_matching` and a
  `host` per route, or subdomains with `subdomain`.

The common idea is that an application is a plain function, or a value with
one, that can be called from another. keg-httpd already has that shape, so
keg's applications can take it too.

## Proposed solution

### Handler

`Handler` takes the settings of today's `Server` that are not about hosting:

```scala
class Handler(
    routes: Seq[Route],
    handleError: (Request, Throwable) => RawResponse = Handler.defaultHandleError,
    debugMode: Boolean = Handler.debugFromEnv,
    secrets: Seq[String] = Seq.empty,
    sessionMaxAgeSeconds: Int = 3600,
    flashMaxAgeSeconds: Int = 60,
    csrfAllowedOrigins: Set[String] = Set.empty,
    interceptors: Seq[Interceptor] = Seq.empty,
    debugInterceptors: Seq[Interceptor] = Seq(Reloader)
) extends ((keg.httpd.Request, keg.httpd.Response) => Unit)
```

It answers requests the way `Server` does today. A handler owns no resources:
creating one adds its routes to its trie and settles its secrets, nothing
more. It can be passed to a `keg.Server`, called from another handler, or
given directly to a `keg.httpd.HttpServer`.

`defaultHandleError` and `debugFromEnv` move from `Server`'s companion to
`Handler`'s.

### Server

`Server` runs one handler on keg-httpd: it starts the `HttpServer`, logs the
addresses it listens on, and reports the bound port. Its primary constructor
takes an httpd handler:

```scala
class Server(
    handler: (keg.httpd.Request, keg.httpd.Response) => Unit,
    listeners: Seq[Listener] = Seq(Listener.Tcp(port = 8080)),
    config: keg.httpd.ServerConfig = keg.httpd.ServerConfig()
)
```

`start`, `stop`, `kill`, `awaitTermination` and `serverPort` are unchanged,
except that `start` always logs "Keg server listening on ...": debug mode is a
property of handlers, which the server no longer knows about.

The companion keeps today's signature as `apply`:

```scala
object Server:
  def apply(
      routes: Seq[Route],
      handleError: (Request, Throwable) => RawResponse = Handler.defaultHandleError,
      listeners: Seq[Listener] = Seq(Listener.Tcp(port = 8080)),
      debugMode: Boolean = Handler.debugFromEnv,
      ...,
      config: keg.httpd.ServerConfig = keg.httpd.ServerConfig()
  ): Server =
    new Server(Handler(routes, handleError, debugMode, ...), listeners, config)
```

This `apply` is a shorthand, not a second way of configuring an application:
it passes its application settings to a `Handler` and keeps none of them.
`keg.Server(routes)`, and every call that passes settings by name, compiles
and behaves as before. A program meets `Handler` only once it needs more than
one application, or a server other than `keg.Server`.

Default arguments are allowed on a constructor and on an `apply` at the same
time, but only `apply` is found without `new`. A server built from a handler
is therefore written `new keg.Server(handler, ...)`.

`Server` keeps a `copy` for its own fields, `handler`, `listeners` and
`config`, so that `server.copy(listeners = ...)` is unchanged. It is no longer
a case class: a function has no useful equality, and the application settings
are no longer fields of `Server`.

### Debug mode and the reloader

`Reloader` is an object, so every handler in debug mode includes the same
interceptor. Each handler gets its own copy of its routes (`/__dev_ws`,
`/__dev_ws.js`) in its own trie. A page opens the websocket on its own host,
so it reaches its own handler. All reload clients share one set, so a reload
reaches every open page of every handler, which is what a restart of the
process should do.

A handler in debug mode logs a warning when it is created, as the server did
when it started.

### Interceptors

Interceptors are part of a handler, and only see the requests of that
handler. An interceptor that keeps global state, such as contrib's
`TimingInterceptor` with its histogram, should be given a different label per
handler. `TimingInterceptor(server = ...)` already takes one:

```scala
val shop = keg.Handler(shopRoutes, interceptors = Seq(TimingInterceptor("shop", initialRoutes = shopRoutes)))
val blog = keg.Handler(blogRoutes, interceptors = Seq(TimingInterceptor("blog", initialRoutes = blogRoutes)))
```

### Exports

`keg.Handler` is exported from the `keg` package, alongside `keg.Server`.

### Examples

These are not part of the proposal: they show programs that it makes
possible, and would go into the documentation.

#### Several sites under different domains

```scala
val shop = keg.Handler(shopRoutes, secrets = Seq(shopSecret))
val blog = keg.Handler(blogRoutes, secrets = Seq(blogSecret))

/** The host of a request, lowercased, without port or trailing dot. */
def host(req: keg.httpd.Request): Option[String] =
  req.headers().get("host").map: h =>
    val noPort =
      if h.startsWith("[") then h.takeWhile(_ != ']') + "]" // IPv6 literal
      else h.takeWhile(_ != ':')
    noPort.stripSuffix(".").toLowerCase

val server = new keg.Server(
  (req, res) =>
    host(req) match
      case Some("shop.example.com" | "www.shop.example.com") => shop(req, res)
      case Some("blog.example.com") => blog(req, res)
      case _ =>
        res.status(421) // Misdirected Request
        res.contentLength(0)
        res.body().close(),
  listeners = Seq(keg.Listener.Tcp(port = 443, tls = Some(keg.Tls.Files(Seq(
    keg.Tls.Identity(shopKey, shopCert),
    keg.Tls.Identity(blogKey, blogCert)
  )))))
)
```

Notes on what such code must get right:

- **Reading the host.** httpd sets `host` from `:authority` for HTTP/2
  requests that have none, so the one header covers both protocols. HTTP/1.1
  requires exactly one host, and httpd rejects requests that break this rule.
  A host can still be missing in HTTP/1.0, and in HTTP/2 requests without
  `:authority`.
- **Unknown hosts.** `421 Misdirected Request` (RFC 9110 §15.5.20) says that
  this server doesn't serve the host. Alternatively, one handler can answer
  every unknown host. No handler's `handleError` sees requests that no
  handler gets.
- **Choosing per request.** Clients reuse an HTTP/2 connection for every host
  that the server's certificate covers (RFC 9113 §9.1.1), so one connection
  can carry requests for several sites. Choosing by connection, e.g. by the
  TLS server name (SNI), would send such requests to the wrong site. The
  server name chooses the certificate, the host chooses the handler.
- **Server name and host.** A TLS client can complete the handshake for one
  name and then send a request for another. A deployment that requires them
  to match compares `req.tlsSession` with the host and answers 421, on which
  clients retry on a new connection. This costs a round trip for requests
  that reuse a connection legitimately.
- **Client certificates.** Client authentication is a setting of the
  listener, the same for all names. A site that requires a certificate asks
  for one with `ClientAuth.Requested` and checks it per request, not per
  connection, for the reasons above.
- **One site under several domains** is one handler that is chosen for
  several names: one trie and one set of cookies.

#### gRPC

A gRPC module, sharing the server and its ports with a keg application:

```scala
val grpc: (keg.httpd.Request, keg.httpd.Response) => Unit = ...
val app = keg.Handler(routes)

new keg.Server((req, res) =>
  if req.headers().get("content-type").exists(_.startsWith("application/grpc"))
  then grpc(req, res)
  else app(req, res)
)
```

## Alternatives considered

### A built-in host dispatcher

keg could provide a handler that chooses by host, e.g. `keg.Hosts(Seq("a.com"
-> a, "*.b.com" -> b), fallback = ...)`, with normalization, wildcards and a
421 for unknown hosts. Programs that serve several domains are advanced enough
to want their own rules: a check of the server name, hosts from
configuration, a default site, logging of misdirected requests. Each would
become an option of `Hosts`, whereas a few lines of `match` express all of
them (see Examples). A dispatcher can be added later, on top of handlers, if
the same rules turn out to be written again and again.

### Several tries in one Server

`Server` would take a map from host to routes, and choose the trie by host.
This keeps one `Server` type, but every per-site setting (secrets,
`handleError`, interceptors, CSRF origins) would need a per-host variant too,
or else be shared where it shouldn't be. It also can't serve anything that
isn't a keg route, such as gRPC.

### The host as part of the route

Routes would take a host, e.g. `@get("/login", host = "blog.example.com")`,
with the host as a virtual first segment of the trie. This fits one
application whose routes differ slightly between domains, not separate sites.
It changes `Route`, `RouteMeta` and the clash rules, and has the same
per-site settings problem as above. It can be added on top of this RFC if the
need arises.

### Several keg.Servers sharing one HttpServer

Each `keg.Server` would register itself with a shared httpd server. This needs
httpd, or a shared object, to decide which keg server gets a request, and to
start only once all of them are registered. The result is the dispatching
function of this RFC plus extra lifecycle coupling. Splitting at the handler
gets the same result with plain values.

### Server(handler) without new

There are three ways to avoid `new`, each with a cost:

- Overloads of `apply` for a handler without defaults, which would require
  `listeners` and `config` to be passed.
- A differently named factory (e.g. `Server.of(handler)`), which is a second
  name for the same thing.
- Making `Server` take only a handler, with application settings always on
  `Handler` (`keg.Server(keg.Handler(routes))`), which breaks every program
  that passes settings to `Server`.

`new` costs the least.

### Naming

`Handler` says what it is to httpd and to the server: the function that
answers requests. `Site` would fit several domains, but reads oddly for a
JSON-only API or one part of a server shared with gRPC. `App` would shadow
`scala.App` after `import keg.*`.

## Impact

### Applications

- `keg.Server(...)` and `server.copy(listeners = ...)` are unchanged.
- `keg.Server.defaultHandleError` and `keg.Server.debugFromEnv` become
  `keg.Handler.defaultHandleError` and `keg.Handler.debugFromEnv`.
- Code that compares servers, or copies application settings of a server
  (e.g. `server.copy(secrets = ...)`), builds a new server instead.
- Code that wants several applications on one server moves the application
  settings from `keg.Server(...)` to `keg.Handler(...)` and writes
  `new keg.Server((req, res) => ..., listeners, config)`.

### keg

- `keg.Handler` holds what `Server` does to answer a request, and is exported
  from the `keg` package.
- `keg.Server` takes a handler, and its companion builds one from today's
  settings. It is no longer a case class, and keeps a `copy` for its own
  fields.
- Handlers in debug mode warn when they are created, rather than the server
  on start.
- The documentation gains the examples above.

keg-httpd is unchanged.

### Security

- Each application has its own secrets. A session or flash cookie signed by
  one site isn't accepted by another, even if a client sends it to the other
  host. Sites that share secrets, as they would within one `Server` today,
  accept each other's cookies.
- The host is chosen by the client. A program that dispatches by host sends a
  request to the application it names, as a client could reach any site of
  the server anyway: each application checks its own requests (CSRF and
  origin checks, authentication), and doesn't rely on another having done
  it.
- A request that no handler gets is answered by the dispatching code, without
  any application's checks or `handleError`.

### Performance

A program with one application runs as today. Dispatching among applications
is a call of the chosen handler, after whatever the program checks, e.g. the
host header. The cost is negligible.
