package keg.transport.httpd

import utest.*
import keg.model.{Cookie, Data, RawResponse, Request, Response}
import keg.transport.Listener
import keg.transport.httpd.HttpdTransport
import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}

object HttpdTransportTest extends TestSuite:

  def withTransport[A](handler: Request => RawResponse)(f: Int => A): A =
    val t = HttpdTransport.init(Seq(Listener.Http("127.0.0.1", 0)), handler)
    t.start()
    try f(t.getListeners.head.asInstanceOf[Listener.Http].port)
    finally
      t.kill()
      t.awaitTermination()

  val client = HttpClient.newHttpClient()

  def send(port: Int, path: String, build: HttpRequest.Builder => HttpRequest.Builder = identity) =
    val req = build(HttpRequest.newBuilder(URI.create(s"http://127.0.0.1:$port$path"))).build()
    client.send(req, HttpResponse.BodyHandlers.ofString())

  val tests = Tests:

    test("request"):
      var seen: Request = null
      var body = ""
      withTransport: req =>
        seen = req
        // the body may be requested several times
        body = new String(req.getBody().readAllBytes()) + new String(req.getBody().readAllBytes())
        Response[Data]("ok")
      .apply: port =>
        send(port, "/a%20b?x=1", _.header("X-Custom", "v").header("Cookie", "a=1; b=2")
          .POST(HttpRequest.BodyPublishers.ofString("hello")))
      assert(seen.method == "POST")
      assert(seen.target == "/a%20b?x=1")
      assert(seen.path == "/a b")
      assert(seen.headers.get("x-custom") == Some("v"))
      assert(seen.cookies.map((k, c) => k -> c.value) == Map("a" -> "1", "b" -> "2"))
      assert(seen.remoteIp.isLoopbackAddress)
      assert(seen.clientCertificate.isEmpty)
      assert(body == "hello")

    test("response"):
      withTransport: _ =>
        Response[Data](
          "hello",
          status = 201,
          headers = Seq("x-a" -> "1", "Content-Type" -> "text/custom", "Content-Length" -> "5", "transfer-encoding" -> "x"),
          cookies = Seq(Cookie("s", "v", path = "/", httpOnly = true, maxAge = 10))
        )
      .apply: port =>
        val res = send(port, "/")
        assert(res.statusCode == 201)
        assert(res.body == "hello")
        assert(res.headers.firstValue("x-a").get == "1")
        // response headers override data headers
        assert(res.headers.allValues("content-type") == java.util.List.of("text/custom"))
        assert(res.headers.firstValue("content-length").get == "5")
        assert(res.headers.firstValue("transfer-encoding").isEmpty)
        assert(res.headers.firstValue("set-cookie").get == "s=v; Path=/; Max-Age=10; HttpOnly; SameSite=Lax")

    test("large response"):
      val big = "x" * 100_000
      withTransport(_ => Response[Data](big)): port =>
        assert(send(port, "/").body == big)

    test("handler exception"):
      withTransport(_ => throw RuntimeException("boom")): port =>
        assert(send(port, "/").statusCode == 500)

    test("https not supported"):
      assertThrows[UnsupportedOperationException]:
        HttpdTransport.init(Seq(Listener.Https("127.0.0.1", 0, null, null)), _ => Response[Data]("x"))

    test("cookie format"):
      val c = Cookie("a", "b", domain = "x.com", expires = java.time.Instant.ofEpochSecond(0), secure = true, sameSite = null)
      assert(Cookie.toHeaderValue(c) == "a=b; Domain=x.com; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Secure")
