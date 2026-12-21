import utest.*
import java.nio.charset.StandardCharsets.US_ASCII
import java.util.concurrent.atomic.AtomicInteger

/** The origin of websocket handshakes is checked before the endpoint runs. */
object WebsocketOriginTest extends TestSuite:

  /** Send a GET request, and return the response's status and how many times
    * the endpoint ran.
    */
  def get(headers: String*): (Int, Int) =
    val invocations = AtomicInteger()
    val server = keg.Server(
      endpoints = Seq(
        keg.model.Endpoint(
          "/ws",
          Seq(keg.Accept.Method("GET"), keg.Accept.Websocket),
          invoke = req =>
            invocations.incrementAndGet()
            if req.isWebsocket then keg.model.WsResponse(_ => ())
            else keg.model.Response[keg.model.Data]("not a websocket")
        )
      ),
      listeners = Seq(keg.Listener.Http("127.0.0.1", 0)),
      debugMode = false,
      csrfAllowedOrigins = Set("https://partner.com")
    )
    server.start()
    try
      val socket = java.net.Socket("127.0.0.1", server.serverPort())
      try
        socket.setSoTimeout(10000)
        val lines = Seq("GET /ws HTTP/1.1", "Host: example.com") ++ headers ++ Seq("", "")
        socket.getOutputStream().write(lines.mkString("\r\n").getBytes(US_ASCII))
        socket.getOutputStream().flush()
        val statusLine = java.io.BufferedReader(java.io.InputStreamReader(socket.getInputStream(), US_ASCII)).readLine()
        (statusLine.split(' ')(1).toInt, invocations.get())
      finally socket.close()
    finally server.kill()

  val handshake = Seq(
    "Connection: Upgrade",
    "Upgrade: websocket",
    "Sec-WebSocket-Version: 13",
    "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ=="
  )

  val tests = Tests:
    test("another origin is rejected, without running the endpoint"):
      val result = get((handshake :+ "Origin: https://evil.com")*)
      assert(result == (403, 0))
    test("the same origin is accepted"):
      val result = get((handshake :+ "Origin: http://example.com")*)
      assert(result == (101, 1))
    test("an allowed origin is accepted"):
      val result = get((handshake :+ "Origin: https://partner.com")*)
      assert(result == (101, 1))
    test("a client without an origin is accepted"):
      val result = get(handshake*)
      assert(result == (101, 1))
    test("a plain GET from another origin is not affected"):
      val result = get("Origin: https://evil.com")
      assert(result == (200, 1))
