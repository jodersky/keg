package app

// A `keg.Server(routes, ...)` serves one application. Under the hood, the
// application is a `keg.Handler`: a function that answers requests, which the
// server runs. A handler can also be called from another function, which
// chooses per request which application answers. This way, several
// applications share a server and its ports: for example several sites under
// different domains, each with its own routes, secrets and error handling.

//snippet:start
object shop:
  @keg.get("/")
  def index() = "Welcome to the shop\n"

  val handler = keg.Handler(keg.routes())

object blog:
  @keg.get("/")
  def index() = "Welcome to the blog\n"

  val handler = keg.Handler(keg.routes())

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
      case Some("shop.example.com") => shop.handler(req, res)
      case Some("blog.example.com") => blog.handler(req, res)
      case _ =>
        res.status(421) // Misdirected Request: this server doesn't serve the host
        res.contentLength(0)
        res.body().close()
)
//snippet:end
/* usage snippet
$ curl -s "http://localhost:8080/" -H "Host: shop.example.com"
Welcome to the shop
*/
/* usage snippet
$ curl -s "http://localhost:8080/" -H "Host: blog.example.com"
Welcome to the blog
*/
/* usage snippet
$ curl -s -o /dev/null -w "%{http_code}\n" "http://localhost:8080/" -H "Host: example.org"
421
*/

// With HTTPS, a listener can serve a certificate per site, chosen by the name
// the client asks for (see `keg.Tls.Files`). The certificate is chosen per
// connection, but the application per request, by the host: clients reuse a
// connection for every host that its certificate covers.
//
// Each application keeps its own settings: give each its own secrets, so that
// one doesn't accept the session cookies of another. Each also checks its own
// requests (CSRF, authentication): the host, and so the application, is
// chosen by the client.
//
// A handler doesn't need to be a keg application, any function `(req, res) =>
// Unit` will do. For example, to serve gRPC alongside a keg application:
//
// ```scala
// new keg.Server((req, res) =>
//   if req.headers().get("content-type").exists(_.startsWith("application/grpc"))
//   then grpc(req, res)
//   else app(req, res)
// )
// ```
//
// A handler can also be run by a `keg.httpd.HttpServer` directly, for programs
// that manage the server themselves.

@main
def main() =
  server.start()
