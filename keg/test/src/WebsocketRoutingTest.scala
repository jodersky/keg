import utest.*
import java.nio.charset.StandardCharsets.US_ASCII
import java.util.concurrent.ConcurrentLinkedQueue
import keg.Accept

/** Websocket handshakes are routed to the endpoints that accept
  * `Accept.Websocket`, and other requests never are.
  */
object WebsocketRoutingTest extends TestSuite:

  val handshake = Seq(
    "Connection: Upgrade",
    "Upgrade: websocket",
    "Sec-WebSocket-Version: 13",
    "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ=="
  )

  /** A server with the given endpoints, each recording its name and the
    * request when it runs.
    */
  class App(endpoints: (String, Seq[Accept], String)*):
    val calls = ConcurrentLinkedQueue[(String, keg.Request)]()

    private val server = keg.Server(
      endpoints = endpoints.map: (path, accepts, name) =>
        keg.Endpoint(
          path,
          accepts,
          invoke = req =>
            calls.add((name, req))
            if req.isWebsocket then keg.WsResponse(_ => ())
            else keg.Response[keg.Data](name)
        ),
      listeners = Seq(keg.Listener.Http("127.0.0.1", 0)),
      debugMode = false
    )

    /** Send a request, and return its status and the endpoints that ran. */
    def send(requestLine: String, headers: String*): (Int, Seq[String]) =
      calls.clear()
      val socket = java.net.Socket("127.0.0.1", server.serverPort())
      try
        socket.setSoTimeout(10000)
        val lines = Seq(requestLine, "Host: 127.0.0.1") ++ headers ++ Seq("", "")
        socket.getOutputStream().write(lines.mkString("\r\n").getBytes(US_ASCII))
        socket.getOutputStream().flush()
        val statusLine = java.io.BufferedReader(java.io.InputStreamReader(socket.getInputStream(), US_ASCII)).readLine()
        import scala.jdk.CollectionConverters.*
        (statusLine.split(' ')(1).toInt, calls.asScala.map(_._1).toSeq)
      finally socket.close()

    def apply[A](f: App => A): A =
      server.start()
      try f(this)
      finally server.kill()

  val tests = Tests:
    test("a page and a websocket share a path"):
      App(("/chat", Seq(Accept.Method("GET")), "page"), ("/chat", Seq(Accept.Websocket), "socket")): app =>
        assert(app.send("GET /chat HTTP/1.1") == (200, Seq("page")))
        assert(app.send("GET /chat HTTP/1.1", handshake*) == (101, Seq("socket")))

    test("the request reports the method the client sent"):
      App(("/ws", Seq(Accept.Websocket), "socket")): app =>
        app.send("GET /ws HTTP/1.1", handshake*)
        val req = app.calls.peek()._2
        assert(req.method == "GET")
        assert(req.isWebsocket)

    test("a plain request to a websocket endpoint is answered 405, without running it"):
      App(("/ws", Seq(Accept.Websocket), "socket")): app =>
        assert(app.send("GET /ws HTTP/1.1") == (405, Seq()))

    test("a handshake to a path without a websocket endpoint is answered 405"):
      App(("/page", Seq(Accept.Method("GET")), "page")): app =>
        assert(app.send("GET /page HTTP/1.1", handshake*) == (405, Seq()))

    test("a handshake to an unknown path is answered 404"):
      App(("/page", Seq(Accept.Method("GET")), "page")): app =>
        assert(app.send("GET /other HTTP/1.1", handshake*) == (404, Seq()))

    test("any method doesn't match handshakes"):
      App(("/any", Seq(Accept.AnyMethod), "any")): app =>
        assert(app.send("POST /any HTTP/1.1", "Content-Length: 0") == (200, Seq("any")))
        assert(app.send("GET /any HTTP/1.1", handshake*) == (405, Seq()))

    test("an endpoint can accept both"):
      App(("/both", Seq(Accept.AnyMethod, Accept.Websocket), "both")): app =>
        assert(app.send("GET /both HTTP/1.1") == (200, Seq("both")))
        assert(app.send("GET /both HTTP/1.1", handshake*) == (101, Seq("both")))

    test("a request with the method WEBSOCKET is not a handshake"):
      App(("/ws", Seq(Accept.Websocket), "socket")): app =>
        assert(app.send("WEBSOCKET /ws HTTP/1.1") == (405, Seq()))
        assert(app.send("WEBSOCKET /ws HTTP/1.1", handshake*) == (405, Seq()))

    test("a request with the method * is an ordinary HTTP method"):
      App(("/ws", Seq(Accept.Websocket), "socket"), ("/star", Seq(Accept.AnyMethod), "star")): app =>
        assert(app.send("* /ws HTTP/1.1") == (405, Seq()))
        assert(app.send("* /star HTTP/1.1") == (200, Seq("star")))

    test("a handshake goes through the origin check, not the CSRF check"):
      App(("/ws", Seq(Accept.Websocket), "socket")): app =>
        assert(app.send("GET /ws HTTP/1.1", (handshake :+ "Origin: https://evil.com")*) == (403, Seq()))
        assert(app.send("GET /ws HTTP/1.1", (handshake :+ "Origin: http://127.0.0.1")*) == (101, Seq("socket")))
