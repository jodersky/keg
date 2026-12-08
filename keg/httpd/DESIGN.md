# httpd: design notes for HTTP/2 and gRPC

This note records how HTTP/2 and gRPC fit into httpd, given its model:
blocking APIs, one virtual thread per exchange.

Status: the exchange/protocol split and HTTP/2 (prior knowledge, and ALPN
over TLS), with tunnels and websockets (RFC 8441), are implemented, see
`http2/`. Not yet: an HPACK dynamic table for responses, the cancellation
signal, gRPC.

Conformance: h2spec 2.6.0 passes all 146 tests over TLS, and 145 in
cleartext; see `H2specMain` in the tests. The one left, "invalid connection
preface", can't pass on a port shared with HTTP/1.1: bytes that aren't the
preface are an HTTP/1.1 request, and a malformed one gets 400.

## HTTP/2

### Public API changes

The API was written with HTTP/2 in mind; few changes are needed.

| | Change |
|---|---|
| `Request.target()` | Maps to `:path`. |
| `Request.authority()`, `scheme()` | New. `:authority`/`:scheme` in HTTP/2; the `host` header and the listener in HTTP/1.1. |
| `Request.version()` | `"HTTP/2"`. |
| `Request.upgradeProtocol()` | Maps to `:protocol` (RFC 8441 extended CONNECT). |
| `Response.closeConnection()` | A hint: in HTTP/2, GOAWAY after this stream; other streams finish. Doc change only. |
| `Response.trailer()` | The "requires a chunked body" precondition is HTTP/1.1 only. |
| Reserved headers | Add `keep-alive`, `proxy-connection`, `upgrade`, `te` (connection-specific: forbidden in HTTP/2, owned by the server in HTTP/1.1). |
| `BodyOutputStream.transferFrom(file)` | sendfile "where the protocol allows": HTTP/2 always copies. |
| `Tunnel.abort()` | Closes the connection in HTTP/1.1, resets the stream (RST_STREAM) in HTTP/2. |
| `ServerConfig` | HTTP/2 section: `maxConcurrentStreams`, `initialWindowSize`, `maxFrameSize`, flood limits. |
| `Listener` | Protocols to offer: ALPN over TLS; in cleartext, the HTTP/2 connection preface is detected ("prior knowledge"). |

Websockets over HTTP/2 are a CONNECT with `:protocol: websocket`, answered
with 200, without `sec-websocket-key`/`accept`. Only `WebSocket.isRequest`
and the handshake in `accept` change; the session runs on the tunnel as is.

### Internals

- One connection, many streams: a reader thread decodes frames and
  dispatches them to streams; frame writes are serialized under a lock (HPACK
  encoder state depends on the order frames are sent); each stream runs the
  handler on its own virtual thread.
- Flush combining: a writer that finds others waiting for the lock leaves
  its frames buffered, and the last one sends them all in one write. With
  many streams on a connection, this is what makes HTTP/2 fast: one write
  per response made each writer wait for the others' system calls.
- Flow control is blocking: a request body `read()` waits on its stream's
  buffer (WINDOW_UPDATE is sent as the application consumes); a response
  `write()` blocks while the stream or connection window is exhausted. The
  window bounds each stream's buffer, so the reader never blocks on a slow
  handler; a peer that exceeds it gets FLOW_CONTROL_ERROR.
- Timeouts and rates reset the stream instead of closing the connection.
  `IoGuard` takes its expiry action as a callback, and "blocked" now means
  waiting for a window or for data, so guards and the watchdog work per
  stream unchanged.
- Unread request bodies aren't drained: RST_STREAM(NO_ERROR), and the
  connection stays usable.
- Abuse protection: Rapid Reset (CVE-2023-44487), CONTINUATION floods, PING,
  SETTINGS and empty frame floods.
- `maxConcurrentStreams` bounds the streams that are open (§5.1.2), as the
  client counts them. Handlers are bounded separately, at twice as many: a
  handler may still be returning once its response is complete, and keeps
  running after a reset (Rapid Reset).
- Browsers only speak HTTP/2 over TLS with ALPN, which requires TLS
  (SSLEngine). Cleartext HTTP/2 with prior knowledge doesn't, and is what
  gRPC uses inside clusters: a good first milestone.

## Sharing between HTTP/1.1 and HTTP/2

Most of `ServerRequest`/`ServerResponse` is protocol-independent. Layers:

```
api        keg.httpd: Request, Response, Tunnel, HttpServer, ServerConfig, Headers
exchange   keg.httpd.exchange: request/response semantics, shared by the protocols
protocol   keg.httpd.http1: HeadParser, body codecs, Http1Connection
           keg.httpd.http2: frames, HPACK, flow control, Http2Connection
transport  keg.httpd.transport: TLS/ALPN, protocol detection, stop/kill per
           connection (the accept loop and permits are in HttpServer)
io         keg.httpd.io: sockets, Platform, buffered input and output, IoGuard
```

The exchange layer holds:

- request: resolving `null` to server defaults, the declared length check
  (413), when to send `100 Continue`, deadline/rate setup, trailers, the
  `bodyConsumed` check;
- response: the state machine (Open, Streaming, Done, Broken, Tunnel), header
  validation, `date`, content length enforcement, HEAD/204/304 discarding,
  write limits, `sendError` replacement, trailer rules.

The protocol plugs in with two interfaces:

```scala
trait RequestSource:               // the body of one request
  def open(limits: Limits): BodyInputStream    // h1: fixed/chunked over BufferedInput; h2: stream buffer
  def discard(): Boolean                       // h1: drain; h2: RST_STREAM, always true

trait ResponseSink:                // the wire side of one response
  def interim(status: Int): Unit               // 100 (later 103)
  def head(status: Int, headers: Headers, endStream: Boolean): Unit
  def data(bufs: Array[ByteBuffer], endStream: Boolean): Unit
  def trailers(t: Headers): Unit
  def abort(): Unit                            // h1: close the connection; h2: RST_STREAM
  def tunnel(): Tunnel
```

Framing stays protocol-specific (chunked vs DATA frames; head and data
gathered in one write). Also shared: `BufferedInput`/`ConnectionOutput` (the
HTTP/2 reader and writer use them for frames), `Headers`, `Syntax`,
`IoGuard`/`Watchdog`, and the transport layer: permits, graceful stop
(HTTP/1.1: close idle connections; HTTP/2: GOAWAY), kill, and shutdown hooks,
which become per exchange rather than per connection.

Do this split as a pure refactor first, checked by the existing tests;
HTTP/2 then only adds a protocol package.

## gRPC

gRPC is HTTP/2 plus conventions: POST to `/pkg.Service/Method`,
`content-type: application/grpc`, `te: trailers`, length-prefixed messages in
the body (1 byte compressed flag, 4 bytes length), metadata as headers
(`-bin` headers in base64), the call deadline in `grpc-timeout`, the result in
trailers (`grpc-status`, `grpc-message`), and "trailers-only" responses for
immediate errors (one HEADERS frame with END_STREAM). Like websockets, it is a
layer on top of the HTTP API.

### What the HTTP layer must provide

1. HTTP/2 (gRPC-Web over HTTP/1.1 could come later in the same layer).
2. Reading the request body and writing the response body concurrently from
   two threads (bidi streaming), as a documented guarantee. HTTP/1.1 is
   almost there, except that `100 Continue` is written by the thread calling
   `req.body()`, which may interleave with response writes from another
   thread: needs a lock.
3. Trailers-only: headers with an empty body and no declared length go out as
   one HEADERS frame with END_STREAM, without `content-length: 0`.
4. Cancellation ("the client is gone": RST_STREAM, GOAWAY, connection loss).
   Blocked reads and writes fail; for handlers that aren't doing I/O,
   `Request.cancelled(): Boolean` and `Request.onCancel(f)`, like
   `Tunnel.onShutdown`. Best effort in HTTP/1.1 (noticed when writes fail).
   Also useful for long polling and server-sent events.
5. Nothing else: `grpc-timeout` maps to `req.body(timeout = remaining)` and
   `res.writeTimeout(remaining)`; streaming calls pass
   `maxSize = Long.MaxValue` and `minRate = DataRate.Off` (streams may be
   idle; the gRPC layer limits the size of each message).

### API: blocking, no StreamObserver

```scala
trait Source[A]:                         // incoming messages
  def next(): Option[A]                  // blocks; None at the end of the client's stream
trait Sink[A]:                           // outgoing messages
  def send(a: A): Unit                   // blocks on flow control; flushes one message
trait CallContext:
  def metadata: Headers
  def deadline: Option[Long]             // nanoTime
  def cancelled: Boolean
  def onCancel(f: () => Unit): Unit

def unary[Q, R](f: (Q, CallContext) => R)
def serverStreaming[Q, R](f: (Q, Sink[R], CallContext) => Unit)
def clientStreaming[Q, R](f: (Source[Q], CallContext) => R)
def bidi[Q, R](f: (Source[Q], Sink[R], CallContext) => Unit)

trait Marshaller[A]:                     // protobuf in a separate module
  def write(a: A, out: OutputStream): Unit
  def read(in: InputStream): A

final class StatusException(val code: Status, message: String) extends Exception(message)
```

The layer does dispatch (path to method), framing, gzip/identity
compression (`grpc-encoding`), a per-message size limit, deadlines,
cancellation, and status mapping (`StatusException`; uncaught exceptions give
UNKNOWN/INTERNAL; trailers-only if nothing was sent yet). JDK only, in its own
package; protobuf and code generation behind `Marshaller`. A bidi handler that
answers each message in turn needs one thread; one that sends independently
spawns a second virtual thread (a small helper can be offered).

### Where the non-blocking parts are

Everything the application sees is blocking. What remains, all inside httpd:

1. the HTTP/2 connection's reader thread: the only demultiplexing point; it
   never runs application code, and flow control guarantees it never waits on
   a stream;
2. the frame writer lock (HPACK state);
3. the watchdog, for deadlines and rates;
4. one callback hook, `onCancel`, for handlers that aren't doing I/O;
5. HTTP/2 keepalive PINGs and ping flood limits (gRPC's "too many pings"
   policy is GOAWAY with ENHANCE_YOUR_CALM).

The websocket session already follows this pattern (reader thread, write
lock, keeper); HTTP/2 applies it to a whole connection.

A gRPC client needs an HTTP/2 client: a separate project that would share
the frame and HPACK code.

## Order

1. Refactor into exchange and protocol layers, no behavior change; fix the
   `100 Continue` race; add the cancellation signal.
2. HTTP/2 cleartext with prior knowledge: frames, HPACK (written here, about
   600 lines with Huffman, to stay dependency-free), flow control, stream
   state machine, SETTINGS, GOAWAY, flood limits. Test with the JDK
   `HttpClient` (it speaks HTTP/2) and `h2spec`.
3. gRPC: framing, status, deadlines, dispatch, compression. Test against
   grpc-java or `grpcurl`.
4. TLS (SSLEngine) with ALPN, for HTTP/2 in browsers.
5. Websockets over HTTP/2 (RFC 8441).
