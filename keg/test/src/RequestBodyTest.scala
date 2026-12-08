import utest.*
import keg.model.Request

object RequestBodyTest extends TestSuite:

  def request(body: String, contentLength: Option[Long] = None, getBody: Option[() => java.io.InputStream] = None) =
    Request(
      method = "POST",
      target = "/",
      headers = keg.util.MultiDict(contentLength.map(l => "content-length" -> Seq(l.toString)).toMap),
      pathParams = Map.empty,
      remainingPathSegments = IndexedSeq.empty,
      cookies = Map.empty,
      session = Map.empty,
      flash = Map.empty,
      getBody = getBody.getOrElse(() => java.io.ByteArrayInputStream(body.getBytes("UTF-8"))),
      remoteIp = java.net.InetAddress.getLoopbackAddress,
      clientCertificate = None
    )

  val tests = Tests:
    test("a body within the limit is read completely"):
      assert(request("x" * 10).text(maxSize = 10) == "x" * 10)
      assert(request("abc").bytes(maxSize = 10).toSeq == "abc".getBytes.toSeq)

    test("a body over the limit throws instead of being truncated"):
      val e = assertThrows[keg.AbortException](request("x" * 11).text(maxSize = 10))
      assert(e.code == 413)
      assertThrows[keg.AbortException](request("x" * 11).bytes(maxSize = 10))

    test("byte-by-byte reads are limited too"):
      val in = request("x" * 11).body(maxSize = 10)
      for _ <- 0 until 10 do assert(in.read() == 'x')
      assert(assertThrows[keg.AbortException](in.read()).code == 413)

    test("readNBytes is limited too"):
      // asking for less than the limit doesn't look further
      assert(request("x" * 20).body(maxSize = 10).readNBytes(5).length == 5)
      // up to the limit: fine if the body ends there, 413 if it doesn't
      assert(request("x" * 10).body(maxSize = 10).readNBytes(100).length == 10)
      val in = request("x" * 11).body(maxSize = 10)
      assert(assertThrows[keg.AbortException](in.readNBytes(100)).code == 413)

    test("a too large Content-Length is rejected before reading"):
      val neverRead = () => throw java.lang.AssertionError("the body must not be read")
      val e = assertThrows[keg.AbortException](
        request("", contentLength = Some(11), getBody = Some(neverRead)).body(maxSize = 10))
      assert(e.code == 413)

    test("a Content-Length within the limit is fine"):
      assert(request("x" * 10, contentLength = Some(10)).text(maxSize = 10) == "x" * 10)
