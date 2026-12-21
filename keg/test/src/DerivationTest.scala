import utest.*

import keg.util.MultiDict

object DerivationTest extends TestSuite:

  /** A POST request with `body`, which records when the body is opened. */
  def postRequest(body: String, events: collection.mutable.ListBuffer[String]) =
    keg.Request(
      method = "POST",
      target = "/",
      headers = keg.Headers.empty,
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
      assert(ep.accepts == Seq(keg.Accept.Method("GET")))

      val response = app.routes.head.asInstanceOf[keg.Endpoint].invoke(
        keg.Request(
          method = "GET",
          target = "/hello/Alice€/42/some/extra/path",
          headers = keg.Headers.empty,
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
        val res = ep.invoke(req.copy(headers = keg.Headers.of("x-ok" -> "1")))
        assert(text(res) == "got hello")
        assert(events.toList == List("check", "body"))

      test("the body is not read if an earlier parameter rejects the request"):
        events.clear()
        val res = ep.invoke(postRequest("hello", events)).asInstanceOf[keg.Response[keg.Data]]
        assert(res.status == 401)
        assert(text(res) == "not ok")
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
        @keg.websocket("/ws/:user")
        def socket(user: String): keg.WsResponse =
          keg.WsResponse:
            channel => ()

        val routes = keg.routes()

      assert(app.routes.length == 1)
      assert(app.routes.head.accepts == Seq(keg.Accept.Websocket))

    test("a built-in instance throws an HttpException"):
      val req = postRequest("", collection.mutable.ListBuffer.empty)
        .copy(pathParams = Map("id" -> "abc"))
      val e = assertThrows[keg.HttpException](DefaultApp.routes.head.invoke(req))
      assert(e.code == 400)
      assert(e.message == "Invalid integer in path")

    test("keg.abort"):
      def get(id: String) =
        val req = postRequest("", collection.mutable.ListBuffer.empty)
          .copy(pathParams = Map("id" -> id))
        assertThrows[keg.HttpException](DefaultApp.routes.head.invoke(req))

      val e1 = get("-1")
      assert(e1.code == 404)
      assert(e1.message == "no such item")

      // the message defaults to the reason phrase
      val e2 = get("-2")
      assert(e2.code == 404)
      assert(e2.message == "Not Found")

    test("invalid JSON"):
      def post(ep: keg.Endpoint, body: String) =
        assertThrows[keg.HttpException](ep.invoke(postRequest(body, collection.mutable.ListBuffer.empty)))
      val Seq(value, typed) = JsonApp.routes.sortBy(_.path)

      val e1 = post(value, "[1, 2")
      assert(e1.code == 400)
      assert(e1.message == "Invalid JSON: exhausted input")

      val e2 = post(typed, """{"title": "x"}""")
      assert(e2.code == 400)
      assert(e2.message.startsWith("Invalid JSON: "))

    test("errors caught in wrap"):
      val req = postRequest("", collection.mutable.ListBuffer.empty)
        .copy(pathParams = Map("id" -> "abc"))
      val res = FailApp.routes.head.invoke(req).asInstanceOf[keg.Response[keg.Data]]
      assert(res.status == 400)
      assert(text(res) == "failed: Invalid integer in path")

    test("a context built by wrap"):
      val events = collection.mutable.ListBuffer.empty[String]
      val req = postRequest("", events).copy(headers = keg.Headers.of("x-user" -> "alice"))
      val res = ContextApp.routes.head.invoke(req)
      assert(text(res) == "hello alice")
      assert(ContextApp.events.toList == List("before", "after"))

    test("a custom reply"):
      val ep = ReplyApp.routes.head

      test("rendered by wrap"):
        val req = postRequest("", collection.mutable.ListBuffer.empty)
          .copy(pathParams = Map("id" -> "2"))
        val res = ep.invoke(req).asInstanceOf[keg.Response[keg.Data]]
        assert(res.status == 200)
        assert(text(res) == """{"item":2}""")

      test("built-in rejections"):
        val req = postRequest("", collection.mutable.ListBuffer.empty)
          .copy(pathParams = Map("id" -> "abc"))
        val res = ep.invoke(req).asInstanceOf[keg.Response[keg.Data]]
        assert(res.status == 400)
        assert(text(res) == """{"error":"Invalid integer in path"}""")

      test("an exception caught by wrap"):
        val req = postRequest("", collection.mutable.ListBuffer.empty)
          .copy(pathParams = Map("id" -> "0"))
        val res = ep.invoke(req).asInstanceOf[keg.Response[keg.Data]]
        assert(res.status == 500)
        assert(text(res) == """{"error":"internal error"}""")

/** An endpoint whose body parameter comes first, before a check that may
  * reject the request. */
object BodyLastApp:
  class Check
  val events = collection.mutable.ListBuffer.empty[String]

  given keg.FromRequest[Check] with
    def fromRequest(req: keg.Request, ctx: Unit) =
      events += "check"
      req.headers.get("x-ok") match
        case Some(_) => Right(Check())
        case None => Left(keg.Response("not ok", 401))

  @keg.post("/")
  def post(body: String, check: Check) = s"got $body"

  val routes = keg.routes()

/** A type with a JSON Reader, and a FromRequest that doesn't read the body. */
object SessionUserApp:
  case class User(name: String) derives upickle.default.ReadWriter

  given keg.FromRequest[User] with
    def fromRequest(req: keg.Request, ctx: Unit) = Right(User("from session"))

  @keg.post("/")
  def post(user: User) = user.name

  val routes = keg.routes()

/** The default config trait. */
object DefaultApp:
  @keg.get("/items/:id")
  def item(id: Int) =
    if id == -1 then keg.abort(404, "no such item")
    if id == -2 then keg.abort(404)
    s"item $id"

  val routes = keg.routes()

/** A config trait that renders its errors itself. */
object failapi extends keg.Api:
  override def wrap(req: keg.Request, next: Context => Reply) =
    try next(())
    catch case e: keg.HttpException => keg.Response(s"failed: ${e.message}", e.code)

object FailApp:
  @failapi.get("/items/:id")
  def item(id: Int) = s"item $id"

  val routes = keg.routes()

/** A config trait with a context, built by `wrap`. */
object contextapi
    extends keg.derivation.BaseApi
    with keg.derivation.StandardFroms
    with keg.derivation.RawReplies:
  case class User(name: String)
  type Context = User

  def wrap(req: keg.Request, next: Context => Reply) =
    ContextApp.events += "before"
    val reply = next(User(req.headers.get("x-user").getOrElse("anonymous")))
    ContextApp.events += "after"
    reply

object ContextApp:
  val events = collection.mutable.ListBuffer.empty[String]

  @contextapi.get("/")
  def hello(user: contextapi.User) = s"hello ${user.name}"

  val routes = keg.routes()

/** A config trait whose endpoints produce JSON values with a status. */
object replyapi extends keg.derivation.BaseApi with keg.derivation.StandardFroms:
  type Context = Unit
  type Reply = (Int, ujson.Value)

  def fail(code: Int, message: String): Reply =
    (code, ujson.Obj("error" -> message))

  def wrap(req: keg.Request, next: Context => Reply) =
    val (code, json) =
      try next(())
      catch
        case e: keg.HttpException => fail(e.code, e.message)
        case _: IllegalStateException => fail(500, "internal error")
    keg.Response(json.render(), code)

  given ToResponse[ujson.Value] with
    def toResponse(value: ujson.Value, ctx: Context) = (200, value)

object ReplyApp:
  @replyapi.get("/items/:id")
  def item(id: Int): ujson.Value =
    if id == 0 then throw IllegalStateException("boom")
    ujson.Obj("item" -> id)

  val routes = keg.routes()

object JsonApp:
  case class Item(name: String) derives upickle.default.ReadWriter

  @keg.post("/a")
  def value(json: ujson.Value) = json

  @keg.post("/b")
  def typed(item: Item) = item.name

  val routes = keg.routes()
