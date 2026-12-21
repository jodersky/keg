import utest.*

object ServerTest extends TestSuite:

  val tests = Tests:
    test("basic"):
      val routes = Seq(
        keg.Route(
          "/hello", Seq(keg.Accept.Method("GET")),
          invoke = (req: keg.Request) =>
            keg.Response(
              "Hello, World!"
            ),
          meta = keg.RouteMeta()
        )
      )

      val server = keg.Server(
        routes = routes,
        listeners = Seq(keg.Listener.Http("::1", 8081)),
      )
      server.start()
      try
        val response = requests.get(s"http://[::1]:8081/hello")
        assert(response.statusCode == 200)
        assert(response.text() == "Hello, World!")
      finally
        server.stop()

    test("not found"):
      val server = keg.Server(
        routes = Seq(),
        listeners = Seq(keg.Listener.Http("::1", 8081)),
      )
      server.start()
      try
        val response = requests.get(s"http://[::1]:8081/unknown", check = false)
        assert(response.statusCode == 404)
      finally
        server.stop()

    test("method not allowed"):
      val routes = Seq(
        keg.Route(
          "/hello", Seq(keg.Accept.Method("GET")),
          invoke = (req: keg.Request) =>
            keg.Response(
              "Hello, World!",
            ),
          meta = keg.RouteMeta()
        )
      )
      val server = keg.Server(
        routes = routes,
        listeners = Seq(keg.Listener.Http("::1", 8081)),
      )
      server.start()
      try
        val response = requests.post(s"http://[::1]:8081/hello", check = false)
        assert(response.statusCode == 405)
      finally
        server.stop()

    test("multiple routes"):
      val routes = Seq(
        keg.Route(
          "/hello", Seq(keg.Accept.Method("GET")),
          invoke = (req: keg.Request) =>
            keg.Response("Hello, World!"),
          meta = keg.RouteMeta()
        ),
        keg.Route(
          "/goodbye", Seq(keg.Accept.Method("GET")),
          invoke = (req: keg.Request) =>
            keg.Response("Goodbye, World!"),
          meta = keg.RouteMeta()
        ),
        keg.Route(
          "/all-methods", Seq(keg.Accept.Method("GET"), keg.Accept.Method("POST"), keg.Accept.Method("PUT"), keg.Accept.Method("DELETE"), keg.Accept.Method("PATCH")),
          invoke = (req: keg.Request) =>
            keg.Response(s"Hello via ${req.method}!"),
          meta = keg.RouteMeta()
        )
      )

      val server = keg.Server(
        routes = routes,
        listeners = Seq(keg.Listener.Http("::1", 8081)),
      )
      server.start()
      try
        val response1 = requests.get(s"http://[::1]:8081/hello")
        assert(response1.statusCode == 200)
        assert(response1.text() == "Hello, World!")

        val response2 = requests.get(s"http://[::1]:8081/goodbye")
        assert(response2.statusCode == 200)
        assert(response2.text() == "Goodbye, World!")

        val methods = Seq("GET", "POST", "PUT", "DELETE", "PATCH")
        for method <- methods do
          val response = requests.send(method)(
            s"http://[::1]:8081/all-methods"
          )
          assert(response.statusCode == 200)
          assert(response.text() == s"Hello via $method!")
      finally
        server.stop()

