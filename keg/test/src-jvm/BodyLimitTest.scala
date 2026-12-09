import utest.*

import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}

object bodyLimitApp extends keg.Api:

  @bodyLimitApp.post("/string")
  def string(body: String) = body.length.toString

  @bodyLimitApp.post("/bytes")
  def bytes(body: Array[Byte]) = body.length.toString

  @bodyLimitApp.post("/point")
  def point(p: ResolutionPoint) = (p.x + p.y).toString

  @bodyLimitApp.post("/echo")
  def echo(body: String) = body

  @bodyLimitApp.post("/stream")
  def stream(body: java.io.InputStream) = body.readAllBytes().length.toString

  @bodyLimitApp.post("/json")
  def json(body: ujson.Value) = body.str.length.toString

  @bodyLimitApp.post("/raw")
  def raw(req: keg.Request) = req.text().length.toString

  val routes = keg.routes()

/** A config object with small limits, for some endpoints only. */
object smallLimits extends keg.Api:
  override def limits = keg.BodyLimits(maxBodySize = 10, maxFormSize = 200, maxUploadSize = 30)

  @smallLimits.post("/small/stream")
  def stream(body: java.io.InputStream) = body.readAllBytes().length.toString

  @smallLimits.post("/small/json")
  def json(body: ujson.Value) = body.str.length.toString

  @smallLimits.post("/small/form")
  def form(data: keg.FormData) = data.fields("a").length.toString

  @smallLimits.post("/small/upload")
  def upload(data: keg.UploadFormData) = data.files.items.size.toString

  // the same endpoint with the default limits
  @bodyLimitApp.post("/default/stream")
  def defaultStream(body: java.io.InputStream) = body.readAllBytes().length.toString

  val routes = keg.routes()

object BodyLimitTest extends TestSuite:

  val limit = keg.BodyLimits().maxBodySize.toInt

  def withServer[T](f: Int => T): T =
    val server = keg.Server(bodyLimitApp.routes ++ smallLimits.routes, listeners = Seq(keg.Listener.Http("localhost", 0)))
    server.start()
    try f(server.serverPort())
    finally server.stop()

  /** Posts `body`, with a Content-Length header or, if `chunked`, without one. */
  def post(port: Int, path: String, body: String, chunked: Boolean = false, contentType: String = "text/plain"): (Int, String) =
    val bytes = body.getBytes("UTF-8")
    val publisher =
      if chunked then HttpRequest.BodyPublishers.ofInputStream(() => java.io.ByteArrayInputStream(bytes))
      else HttpRequest.BodyPublishers.ofByteArray(bytes)
    val response = HttpClient.newHttpClient().send(
      HttpRequest.newBuilder(URI.create(s"http://localhost:$port$path"))
        .header("Content-Type", contentType).POST(publisher).build(),
      HttpResponse.BodyHandlers.ofString()
    )
    (response.statusCode(), response.body())

  val tests = Tests:
    test("bodies within the limit are read completely"):
      withServer: port =>
        for path <- Seq("/string", "/bytes", "/stream", "/raw"); chunked <- Seq(false, true) do
          assert(post(port, path, "x" * limit, chunked) == (200, limit.toString))
        val json = "\"" + "x" * (limit - 2) + "\""
        assert(post(port, "/json", json) == (200, (limit - 2).toString))

    test("bodies over the limit are rejected with 413, not truncated"):
      // (not /raw: `req.text()` has the server's limits)
      withServer: port =>
        for path <- Seq("/string", "/bytes", "/stream"); chunked <- Seq(false, true) do
          val (status, _) = post(port, path, "x" * (limit + 1), chunked)
          assert(status == 413)
        val json = "\"" + "x" * limit + "\""
        assert(post(port, "/json", json)._1 == 413)
        assert(post(port, "/json", json, chunked = true)._1 == 413)

    test("limits can be overridden in a config object"):
      withServer: port =>
        assert(post(port, "/small/stream", "x" * 10) == (200, "10"))
        assert(post(port, "/small/stream", "x" * 11)._1 == 413)
        assert(post(port, "/small/json", "\"" + "x" * 8 + "\"") == (200, "8"))
        assert(post(port, "/small/json", "\"" + "x" * 9 + "\"")._1 == 413)

        val urlencoded = "application/x-www-form-urlencoded"
        assert(post(port, "/small/form", "a=" + "x" * 198, contentType = urlencoded) == (200, "198"))
        assert(post(port, "/small/form", "a=" + "x" * 199, contentType = urlencoded)._1 == 413)

        def upload(sizes: Int*) =
          sizes.zipWithIndex.map((size, i) =>
            s"--XX\r\nContent-Disposition: form-data; name=\"f$i\"; filename=\"f$i\"\r\n\r\n${"x" * size}\r\n"
          ).mkString + "--XX--\r\n"
        val multipart = "multipart/form-data; boundary=XX"
        assert(post(port, "/small/upload", upload(15, 15), contentType = multipart) == (200, "2"))
        assert(post(port, "/small/upload", upload(15, 16), contentType = multipart)._1 == 413)

    test("other config objects keep their own limits"):
      withServer: port =>
        assert(post(port, "/default/stream", "x" * 1000) == (200, "1000"))

    test("String and Array[Byte] parameters get the raw body, case classes JSON"):
      withServer: port =>
        assert(post(port, "/echo", "hello, not JSON") == (200, "hello, not JSON"))
        assert(post(port, "/echo", "\"quoted\"") == (200, "\"quoted\""))
        assert(post(port, "/bytes", "hello") == (200, "5"))
        assert(post(port, "/point", """{"x": 1, "y": 2}""", contentType = "application/json") == (200, "3"))

