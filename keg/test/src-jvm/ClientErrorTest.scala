import utest.*

import java.io.{BufferedReader, InputStreamReader}
import java.net.Socket
import java.nio.charset.StandardCharsets

/** Errors raised by the server while a handler reads the request: the
  * client's fault, answered through keg's `handleError` as `HttpException`s.
  */
object ClientErrorTest extends TestSuite:

  // tells keg's answers apart from httpd's
  def renderError(req: keg.Request, error: Throwable): keg.RawResponse = error match
    case e: keg.HttpException => keg.Response(s"rejected ${e.code}", e.code)
    case _ => keg.Response("uncaught", 500)

  def withServer(
      invoke: keg.Request => keg.RawResponse,
      config: keg.httpd.ServerConfig = keg.httpd.ServerConfig()
  )(f: Int => Unit): Unit =
    val server = keg.Server(
      endpoints = Seq(keg.Endpoint("/", Seq(keg.Accept.Method("POST")), invoke = invoke)),
      handleError = renderError,
      listeners = Seq(keg.Listener.Http("::1", 0)),
      config = config
    )
    server.start()
    try f(server.serverPort())
    finally
      server.kill()
      server.awaitTermination()

  /** Sends a raw request, returns the status line and the body. */
  def exchange(port: Int, request: String): (String, String) =
    val s = Socket("::1", port)
    try
      s.getOutputStream.write(request.getBytes(StandardCharsets.UTF_8))
      val in = BufferedReader(InputStreamReader(s.getInputStream, StandardCharsets.UTF_8))
      val status = in.readLine()
      var length = 0
      var line = in.readLine()
      while line.nonEmpty do
        if line.toLowerCase.startsWith("content-length:") then length = line.drop(15).trim.toInt
        line = in.readLine()
      val body = new Array[Char](length)
      var n = 0
      while n < length do n += in.read(body, n, length - n)
      (status, String(body))
    finally s.close()

  val readBody: keg.Request => keg.RawResponse = req =>
    keg.Response(req.body(keg.BodyOptions(maxSize = 10)).readAllBytes().length.toString)

  val tests = Tests:
    test("body over the limit: 413"):
      withServer(readBody): port =>
        val (status, body) = exchange(port, "POST / HTTP/1.1\r\nhost: x\r\ncontent-length: 20\r\n\r\n")
        assert(status == "HTTP/1.1 413 Content Too Large")
        assert(body == "rejected 413")

    test("the server's default limit is configurable"):
      withServer(req => keg.Response(req.text()), keg.httpd.ServerConfig(maxBodySize = 5)): port =>
        val (status, body) = exchange(port, "POST / HTTP/1.1\r\nhost: x\r\ncontent-length: 6\r\n\r\n")
        assert(status == "HTTP/1.1 413 Content Too Large")
        assert(body == "rejected 413")
        val (ok, echoed) = exchange(port, "POST / HTTP/1.1\r\nhost: x\r\ncontent-length: 5\r\n\r\nhello")
        assert(ok == "HTTP/1.1 200 OK")
        assert(echoed == "hello")

    test("malformed body: 400"):
      withServer(readBody): port =>
        val (status, body) = exchange(port, "POST / HTTP/1.1\r\nhost: x\r\ntransfer-encoding: chunked\r\n\r\nzz\r\n")
        assert(status == "HTTP/1.1 400 Bad Request")
        assert(body == "rejected 400")

    test("the handler's own timeout: 500"):
      // e.g. a call to another service: not the client's fault
      withServer(_ => throw java.net.SocketTimeoutException("upstream")): port =>
        val (status, body) = exchange(port, "POST / HTTP/1.1\r\nhost: x\r\ncontent-length: 0\r\n\r\n")
        assert(status == "HTTP/1.1 500 Internal Server Error")
        assert(body == "uncaught")
