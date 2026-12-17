import utest.*
import keg.main.Interceptor
import keg.model.{Data, Endpoint, RawResponse, Request, Response}

object InterceptorTest extends TestSuite:

  val request = Request(
    method = "GET",
    target = "/",
    headers = keg.Headers.empty,
    pathParams = Map.empty,
    remainingPathSegments = IndexedSeq.empty,
    cookies = Map.empty,
    session = Map.empty,
    flash = Map.empty,
    body = _ => java.io.InputStream.nullInputStream(),
    remoteIp = java.net.InetAddress.getLoopbackAddress,
    clientCertificate = None,
    scope = keg.Scope()
  )

  /** The events of a request passing through interceptors a, b and c, of which
    * `rejecting` responds without calling `next`.
    */
  def run(rejecting: Option[String] = None): List[String] =
    val events = List.newBuilder[String]

    def interceptor(name: String) = new Interceptor:
      def intercept(request: Request, endpoint: Endpoint, next: Request => RawResponse): RawResponse =
        events += s"$name in"
        val response =
          if rejecting.contains(name) then Response[Data]("rejected", 401)
          else next(request)
        events += s"$name out"
        response

    val invoke: Request => RawResponse = _ =>
      events += "endpoint"
      Response[Data]("ok")

    val composed = Interceptor.compose(Seq("a", "b", "c").map(interceptor))
    composed(request, Endpoint("/", invoke = invoke), invoke)
    events.result()

  val tests = Tests:
    test("the first interceptor is the outermost"):
      val events = run()
      assert(events == List("a in", "b in", "c in", "endpoint", "c out", "b out", "a out"))

    test("an interceptor that responds itself skips only the ones after it"):
      val events = run(rejecting = Some("b"))
      assert(events == List("a in", "b in", "b out", "a out"))
