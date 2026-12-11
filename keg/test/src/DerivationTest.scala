import utest.*

import keg.util.MultiDict

object DerivationTest extends TestSuite:

  /** A POST request with `body`, which records when the body is opened. */
  def postRequest(body: String, events: collection.mutable.ListBuffer[String]) =
    keg.Request(
      method = "POST",
      target = "/",
      headers = MultiDict.empty,
      pathParams = Map(),
      remainingPathSegments = IndexedSeq(),
      cookies = Map(),
      session = Map(),
      flash = Map(),
      body = _ =>
        events += "body"
        java.io.ByteArrayInputStream(body.getBytes("UTF-8"))
      ,
      remoteIp = java.net.InetAddress.getLoopbackAddress(),
      clientCertificate = None,
      scope = keg.Scope()
    )

  def text(response: keg.RawResponse): String =
    val bytes = java.io.ByteArrayOutputStream()
    response.asInstanceOf[keg.Response[keg.Data]].data.write(bytes)
    new String(bytes.toByteArray, "UTF-8")

  val tests = Tests:
    test("empty routes"):
      object app:
        val routes = keg.routes()

      assert(app.routes.isEmpty)

    test("simple endpoint derivation"):
      object app:
        @keg.get("/hello/:name/:suffix/*")
        def hello(name: String, suffix: Int, request: keg.Request): keg.Response[String] =
          keg.Response(s"Hello, ${name}! Suffix is: ${suffix}, remaining path: ${request.remainingPathSegments.mkString("/")}" )

        val routes = keg.routes()

      assert(app.routes.length == 1)
      val ep = app.routes.head.asInstanceOf[keg.Endpoint]
      assert(ep.path == "/hello/:name/:suffix/*")
      assert(ep.methods == Seq("GET"))

      val response = app.routes.head.asInstanceOf[keg.Endpoint].invoke(
        keg.Request(
          method = "GET",
          target = "/hello/Alice€/42/some/extra/path",
          headers = MultiDict.empty,
          pathParams = Map("name" -> "Alice€", "suffix" -> "42"),
          remainingPathSegments = IndexedSeq("some", "extra", "path"),
          cookies = Map(),
          session = Map(),
          flash = Map(),
          body = _ => java.io.ByteArrayInputStream(Array()),
          remoteIp = java.net.InetAddress.getLoopbackAddress(),
          clientCertificate = None,
          scope = keg.Scope()
        )
      )
      val bytes = java.io.ByteArrayOutputStream()
      response.asInstanceOf[keg.Response[keg.Data]].data.write(bytes)
      assert(new String(bytes.toByteArray, "UTF-8") == "Hello, Alice€! Suffix is: 42, remaining path: some/extra/path")

    test("FromPath not found"):
      val err = utest.assertCompileError("""
        object app:
          class Foo

          @keg.get("/item/:id")
          def getItem(id: Foo): keg.Response[keg.Data] =
            keg.Response(s"Item ID: $id")

          val routes = keg.routes()
      """)
      assert(err.msg.contains("No given instance of FromPath[app.Foo] found"))

    test("FromBody"):
      import BodyLastApp.events
      val ep = BodyLastApp.routes.head.asInstanceOf[keg.Endpoint]

      test("the body parameter is extracted last"):
        events.clear()
        val req = postRequest("hello", events)
        val res = ep.invoke(req.copy(headers = MultiDict.fromPairs(Seq("x-ok" -> "1"))))
        assert(text(res) == "got hello")
        assert(events.toList == List("check", "body"))

      test("the body is not read if an earlier parameter aborts"):
        events.clear()
        val err = assertThrows[keg.AbortException](ep.invoke(postRequest("hello", events)))
        assert(err.code == 401)
        assert(events.toList == List("check"))

    test("only one parameter can read the body"):
      val err = utest.assertCompileError("""
        object app:
          @keg.post("/")
          def post(a: String, b: Array[Byte]) = "ok"

          val routes = keg.routes()
      """)
      assert(err.msg.contains("Only one parameter can read the request body, but 'a' and 'b' do"))

    test("a FromRequest wins over the generic JSON FromBody"):
      val events = collection.mutable.ListBuffer.empty[String]
      val res = SessionUserApp.routes.head.asInstanceOf[keg.Endpoint].invoke(postRequest("""{"name": "from body"}""", events))
      assert(text(res) == "from session")
      assert(events.isEmpty)

    test("FromRequest not found"):
      val err = utest.assertCompileError("""
        object app:
          class Foo

          @keg.get("/item/")
          def getItem(id: Foo): keg.Response[keg.Data] =
            keg.Response(s"Item ID: $id")

          val routes = keg.routes()
      """)
      assert(err.msg.contains("No given instance of FromRequest[app.Foo] found"))

    test("ToResponse not found"):
      val err = utest.assertCompileError("""
        object app:
          class Foo

          @keg.get("/item/:id")
          def getItem(id: String): Foo =
            Foo()

          val routes = keg.routes()
      """)
      assert(err.msg.contains("No given instance of ToResponse[app.Foo] found") )

    test("websocket derivation"):
      object app:
        @keg.get("/ws/:user")
        def socket(user: String): keg.WsResponse =
          keg.WsResponse:
            channel => ()

        val routes = keg.routes()

      assert(app.routes.length == 1)

    test("error annotations"):
      object app:
        @keg.error()
        def recovery(): keg.Response[keg.Data] =
          keg.Response("fail", 500)

        val routes = keg.routes()

      assert(app.routes.length == 1)
      assert(app.routes.head.isInstanceOf[keg.Recovery])

/** An endpoint whose body parameter comes first, before a check that may
  * reject the request. */
object BodyLastApp:
  class Check
  val events = collection.mutable.ListBuffer.empty[String]

  given keg.FromRequest[Check] with
    def fromRequest(req: keg.Request, ctx: Unit) =
      events += "check"
      req.headers.get("x-ok") match
        case Some(_) => keg.Result.Continue(Check())
        case None => keg.Result.Abort(401, "not ok")

  @keg.post("/")
  def post(body: String, check: Check) = s"got $body"

  val routes = keg.routes()

/** A type with a JSON Reader, and a FromRequest that doesn't read the body. */
object SessionUserApp:
  case class User(name: String) derives upickle.default.ReadWriter

  given keg.FromRequest[User] with
    def fromRequest(req: keg.Request, ctx: Unit) = keg.Result.Continue(User("from session"))

  @keg.post("/")
  def post(user: User) = user.name

  val routes = keg.routes()
