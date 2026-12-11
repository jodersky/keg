import utest.*
import keg.model.{BodyOptions, Request}

/** The body helpers pass their options on; the server enforces them (see
  * HttpdTest and BodyLimitTest).
  */
object RequestBodyTest extends TestSuite:

  def request(body: BodyOptions => java.io.InputStream) =
    Request(
      method = "POST",
      target = "/",
      headers = keg.util.MultiDict.empty,
      pathParams = Map.empty,
      remainingPathSegments = IndexedSeq.empty,
      cookies = Map.empty,
      session = Map.empty,
      flash = Map.empty,
      body = body,
      remoteIp = java.net.InetAddress.getLoopbackAddress,
      clientCertificate = None,
      scope = keg.Scope()
    )

  val tests = Tests:
    test("text and bytes read the whole body, with the options given"):
      var seen = List.empty[BodyOptions]
      val req = request: options =>
        seen ::= options
        java.io.ByteArrayInputStream("héllo".getBytes("UTF-8"))
      assert(req.text() == "héllo")
      assert(req.bytes(BodyOptions(maxSize = 10)).toSeq == "héllo".getBytes("UTF-8").toSeq)
      assert(req.text(charset = "ISO-8859-1") == String("héllo".getBytes("UTF-8"), "ISO-8859-1"))
      assert(seen.reverse == List(BodyOptions(), BodyOptions(maxSize = 10), BodyOptions()))

