package app

// Keg itself does not implement the actual handling of network requests.
// Instead, it factors those out to so-called *transports*. A transport is the
// subsystem which handles the low-level reading and writing of network streams
// which make up the HTTP protocol.
//
// Keg is structured in such a way that the transport for a keg server can be
// swapped out. Or, put differently, you can essentially think of keg as being a
// large wrapper around a transport, which does that actual request handling.
//
// Out-of-the-box, keg comes with two transports:
//
// 1. `keg.transport.httpd.HttpdTransport`, based on httpd, an HTTP/1.1
//    server written for keg: blocking I/O with a (virtual) thread per
//    connection, websockets, and protection against misbehaving clients
//    (timeouts, minimum data rates, size limits). It runs on the JVM and on
//    Scala Native; HTTPS is only available on the JVM.
//
//    This transport is the **default on both platforms**.
//
// 1. `keg.transport.UndertowTransport`, based on the Undertow webserver. This
//    is a very stable and feature-complete webserver for Java. Unfortunately
//    however, it does not work with ScalaNative and also has issues when built
//    as a GraalVM native image.
//
// Here is a more detailed comparison of the transports:
//
// | feature    | HttpdTransport | UndertowTransport |
// |------------|----------------|-------------------|
// | HTTP/1.1   | yes            | yes               |
// | HTTP/2.0   | no             | yes               |
// | HTTPS      | only on JVM    | yes               |
// | websockets | yes            | yes               |
// | JVM        | yes            | yes               |
// | native     | yes            | no                |
//
// You can switch out the transport simply by passing it as an argument to
// `keg.Server`. For example, here we explicitly tell keg to use httpd (on the
// JVM, `keg.transport.UndertowTransport` works the same way):
//snippet:start
@keg.get("/hello")
def hello() =
  "hello world\n"

val routes = keg.routes()

val server = keg.Server(
  routes,
  transport = keg.transport.httpd.HttpdTransport
)
//snippet:end
/* usage snippet
$ curl http://localhost:8080/hello
hello world
*/

// You can also implement your own transport if you like. A transport is a
// `keg.transport.Transport`, whose `init` method receives the listeners to
// bind to and the request handler, and returns a `BackendServer` which keg
// starts and stops. Take a look at the
// [Transport](keg/src/keg/transport/Transport.scala) trait to see what you
// need.

@main
def main() =
  server.start()
