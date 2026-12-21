# keg-httpd

A small HTTP server for the JVM and Scala Native, with no dependencies. It
serves HTTP/1.1 and HTTP/2 (over TLS with ALPN, or in cleartext with prior
knowledge), websockets over both, and tunnels (upgrades and CONNECT).

It is keg's default transport, but stands on its own: it deals with sockets,
framing and protection against misbehaving clients, and leaves routing,
decoding of paths and queries, and content handling to the application.

Its model is blocking: one virtual thread per connection (and per HTTP/2
stream), plain `InputStream`s and `OutputStream`s, no callbacks.

## Example

```scala
import keg.httpd.*

val handler: (Request, Response) => Unit = (req, res) =>
  val body = s"${req.method()} ${req.target()}\n".getBytes("UTF-8")
  res.header("content-type", "text/plain")
  res.contentLength(body.length)
  val out = res.body()
  out.write(body)
  out.close()

val server = HttpServer(handler, Seq(Listener.Tcp("::", 8080)))
server.start()
sys.addShutdownHook:
  server.stop()             // graceful: finish what's in progress
  server.awaitTermination()
```

## Performance

A simple benchmark for a basic "GET" endpoint that returns a static string shows
that keg-httpd is competitive with other web servers. Throughput in requests per
second:

| requests/s                            | keg-httpd | Undertow |  Netty | Helidon |
|---------------------------------------|----------:|---------:|-------:|--------:|
| HTTP/1.1, 16 connections              |      294k |     372k |   400k |    282k |
| HTTP/1.1, 4096 connections            |      760k |     785k |   885k |    673k |
| HTTP/2, 1 connection × 100 streams    |      350k |      97k |   210k |    150k |
| HTTP/2, 16 connections × 16 streams   |    1,257k |     677k | 1,069k |    332k |
| HTTP/2, 4096 connections × 16 streams |    1,036k |     785k | 1,081k |    926k |

Memory, measured with 10,000 idle connections:

|                                       | keg-httpd | Undertow |  Netty | Helidon |
|---------------------------------------|----------:|---------:|-------:|--------:|
| Heap per idle connection              |   11.3 kB |   2.0 kB | 2.1 kB | 20.0 kB |

The p99 latency stands out in two places:

- HTTP/1.1, 4096 connections: Netty reaches 594 ms.
- HTTP/2, 4096 × 16: 221 ms for keg-httpd, 1,093 ms for Undertow, 112 ms for
  Netty and 132 ms for Helidon.

The HTTP/2 case with 4096 connections × 1 stream is left out because the load
generator, not the servers, was the bottleneck.

These numbers were obtained by running the benchmarks in
[bench/loadtest/](../../bench/loadtest/) on a 2023 desktop computer, AMD Ryzen 9
5900X (12 cores, 24 threads, two CCDs), 31 GiB RAM, running Debian 13, Linux
6.12, JDK 25. The server and the load generator (wrk for HTTP/1.1, h2load for
HTTP/2) ran on the same machine over loopback, each pinned to one CCD. Each
throughput figure is from three 45 second runs, after a 15 second warmup.

Note that keg-httpd and Helidon both offer an easy to use blocking API, running
handlers on virtual threads. Netty and Undertow are designed around callbacks
and were measured with handlers running directly on their I/O threads. Exposing
a blocking API on top of them requires handing each request off to another
thread, which these benchmarks don't measure.

## API

All in `keg.httpd`:

- `HttpServer(handler, listeners, config)`: `start()`, `stop()` (graceful),
  `kill()`, `awaitTermination()`, `boundAddresses`. The handler is called for
  every request, on the connection's thread, and returns once it has sent its
  response.
- `Listener.Tcp(host, port, tls = ...)` and `Listener.Unix(path, tls = ...)`.
  TLS, with ALPN for HTTP/2 (JVM only), from PEM files reloaded when they
  change, `Tls.Files(key, cert)` (or several identities chosen by SNI,
  `Tls.Files(Seq(Tls.Identity(key, cert), ...), clientCas, clientAuth)`), or
  from an `SSLContext`, `Tls.Context(sslContext, clientAuth, configure)`.
- `Request`: `method()`, `target()` (raw, undecoded), `version()`,
  `headers()`, `remoteAddress()`, `tlsSession()`, `body(maxSize, timeout,
  minRate)` (read once, as a stream), `trailers()`.
- `Response`: `status()`, `header()`, `contentLength()`, `trailer()`,
  `body()` (an `OutputStream`, with `transferFrom` for streams and files),
  per-response write timeouts and rates, `closeConnection()`, `tunnel()`.
  Everything is set before the body is opened; closing the body ends the
  response. Without a declared length, the body is chunked (HTTP/1.1) or
  sent as it is written (HTTP/2).
- `Tunnel`: a raw byte stream once the response is sent: `in`, `out`,
  timeouts, `abort()`, and `onShutdown(f)` to hear of a graceful stop.
- `websocket.WebSocket`: `isRequest(req)`, then `accept(req, res) { session
  => ... }` with blocking `receive()` and `send()`.
- `ServerConfig`: limits and defaults (request line and header sizes, body
  size, header, idle and body timeouts, minimum data rates, connection count)
  and `Http2Config` (enabled, concurrent streams, window sizes).

A handler that fails before sending gets a 500 (or 400, 408, 413 for the
corresponding exceptions). When the client goes away, reads and writes throw
a `ConnectionClosedException` (HTTP/2: `StreamResetException`), which the
server logs at DEBUG.

Logging goes to `System.Logger` `keg.httpd`.

## Internals

Sources are organized by layer:

```
keg.httpd            API: Request, Response, Tunnel, HttpServer, ServerConfig, Headers
keg.httpd.exchange   request and response semantics, shared by both protocols
keg.httpd.http1      head parser, body codecs (fixed, chunked), the HTTP/1.1 connection
keg.httpd.http2      frames, HPACK, flow control, the HTTP/2 connection
keg.httpd.transport  per connection: TLS handshake and ALPN, protocol detection, stop and kill
keg.httpd.io         sockets, TLS over SSLEngine, buffered input and output, timeouts
keg.httpd.websocket  websockets, over a tunnel
```

- **Threads.** Each connection runs on its own virtual thread (platform
  threads on Scala Native). HTTP/1.1 requests on a connection are served one
  after another on that thread. HTTP/2 has a reader thread per connection
  that decodes frames and never runs application code, and each stream's
  handler gets its own virtual thread.
- **Exchange layer.** The response state machine, header validation, the
  `date` header, content length checks, HEAD/204/304, `100 Continue` and
  error responses are written once; each protocol only provides how a head,
  data and trailers go on the wire.
- **Timeouts and rates.** Every blocking read and write runs under an
  `IoGuard` (deadline and minimum rate), checked by one watchdog thread per
  server that unblocks it on expiry. In HTTP/2 the guards are per stream, and
  an expiry resets the stream rather than closing the connection.
- **Writing.** A response's head, and its body if it is small, are gathered
  in a 4 KiB buffer and sent in one write. A larger body isn't copied: it
  goes out together with the buffer in one gathering write (`writev`). Files
  go out with `sendfile` where possible (HTTP/1.1). HTTP/2 serializes frames
  under a lock, and combines flushes: when writers queue up, the last one
  sends all their frames in one write.
- **HTTP/2 flow control** is blocking: a body `read()` waits for data, and
  the window is reopened as the application consumes it; a `write()` waits
  for window. Since windows bound what each stream buffers, the reader never
  waits on a slow handler.
- **HPACK** is written here (with Huffman decoding). Response headers are
  never indexed, which also keeps them safe from compression attacks.
- **Protection.** Limits on sizes, counts, time and rates for both
  protocols; for HTTP/2 also flood limits (Rapid Reset, PING, SETTINGS,
  CONTINUATION, empty frames), and handlers bounded separately from streams.
- **Graceful stop.** Idle HTTP/1.1 connections are closed, HTTP/2
  connections get GOAWAY, requests in progress finish, tunnels are told
  through `onShutdown`.
- **Platforms.** The same sources serve the JVM and Scala Native, except
  `io.Platform` (sockets) and TLS, which is JVM only for now.

## Testing

`./mill keg.httpd.__.test` runs the tests on both platforms. HTTP/2
conformance is checked with [h2spec](https://github.com/summerwind/h2spec),
see `test/src-jvm/H2specMain.scala`: all 146 tests pass over TLS, and 145 in
cleartext. The remaining one, an invalid connection preface, can't pass on a
port shared with HTTP/1.1, where those bytes are an HTTP/1.1 request.

Load tests against Undertow, Netty and Helidon are in `bench/loadtest`.
