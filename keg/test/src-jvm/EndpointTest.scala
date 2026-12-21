import utest.*

object EndpointTest extends TestSuite:

  def withServer(endpoints: Seq[keg.Endpoint])(fn: String => Unit): Unit =
    val server = keg.Server(
      endpoints = endpoints,
      listeners = Seq(keg.Listener.Http("::1", 0))
    )
    server.start()
    try
      fn(s"http://[::1]:${server.serverPort()}")
    finally
      server.stop()

  val tests = Tests:
    test("root request"):
      val endpoints = Seq(
        keg.Endpoint("/", Seq(keg.Accept.Method("GET")),
          invoke = (req: keg.Request) =>
            keg.Response(
              data = "Welcome to the root!",
            ),
          meta = keg.EndpointMeta()
        )
      )

      withServer(endpoints) { baseUrl =>
        val response = requests.get(s"$baseUrl/")
        assert(response.statusCode == 200)
        assert(response.text() == "Welcome to the root!")
      }

    test("request"):
      val endpoints = Seq(
        keg.Endpoint(
          "/echo", Seq(keg.Accept.Method("POST")),
          invoke = (req: keg.Request) =>
            keg.Response(
              data = req.text(),
              headers = Seq(
                "x-pong" -> req.headers.get("x-ping").getOrElse("no ping")
              ),
              status = req.headers.get("x-status").map(_.toInt).getOrElse(200)
            ),
          meta = keg.EndpointMeta()
        )
      )

      withServer(endpoints) { baseUrl =>
        val response = requests.post(
          url = s"$baseUrl/echo",
          data = "Hello, Keg!"
        )
        assert(response.statusCode == 200)
        assert(response.text() == "Hello, Keg!")
        assert(response.headers.get("x-pong").contains(Seq("no ping")))

        val responseWithHeader = requests.post(
          url = s"$baseUrl/echo",
          headers = Map("x-ping" -> "ping-value")
        )
        assert(responseWithHeader.statusCode == 200)
        assert(responseWithHeader.text() == "")
        assert(responseWithHeader.headers.get("x-pong").contains(Seq("ping-value")))

        val responseWithStatus = requests.post(
          url = s"$baseUrl/echo",
          headers = Map("x-status" -> "201")
        )
        assert(responseWithStatus.statusCode == 201)
      }

    test("cookies"):
      val endpoints = Seq(
        keg.Endpoint(
          "/cookies", Seq(keg.Accept.Method("GET")),
          invoke = (req: keg.Request) =>
            keg.Response(
              data = "Cookies!",
              cookies = Seq(
                keg.Cookie("session_id", "abc123", path = "/"),
                keg.Cookie("theme", "dark", path = "/")
              )
            ),
          meta = keg.EndpointMeta()
        )
      )

      withServer(endpoints) { baseUrl =>
        val response = requests.get(s"$baseUrl/cookies")
        assert(response.statusCode == 200)
        assert(response.text() == "Cookies!")
        val setCookieHeaders = response.headers.get("set-cookie").getOrElse(Seq())
        assert(setCookieHeaders.exists(_.startsWith("session_id=abc123")))
        assert(setCookieHeaders.exists(_.startsWith("theme=dark")))
      }

    test("session"):
      val endpoints = Seq(
        keg.Endpoint(
          "/set-session", Seq(keg.Accept.Method("GET")),
          invoke = (req: keg.Request) =>
            keg.Response(
              data = "Session Set!",
              session = Map("session_id" -> "xyz789")
            ),
          meta = keg.EndpointMeta()
        ),
        keg.Endpoint(
          "/get-session", Seq(keg.Accept.Method("GET")),
          invoke = (req: keg.Request) => {
            val sessionId = req.session.get("session_id").getOrElse("no-session")
            keg.Response(
              data = s"Session ID: $sessionId"
            )
          },
          meta = keg.EndpointMeta()
        )
      )

      withServer(endpoints): baseUrl =>
        val sess = requests.Session()

        val initialResponse = sess.get(s"$baseUrl/get-session")
        assert(initialResponse.statusCode == 200)
        assert(initialResponse.text() == "Session ID: no-session")

        val setResponse = sess.get(s"$baseUrl/set-session")
        assert(setResponse.statusCode == 200)

        val getResponse = sess.get(s"$baseUrl/get-session")
        assert(getResponse.statusCode == 200)
        assert(getResponse.text() == "Session ID: xyz789")

        val getResponseNoSession = requests.get(s"$baseUrl/get-session")
        assert(getResponseNoSession.statusCode == 200)
        assert(getResponseNoSession.text() == "Session ID: no-session")

    test("flash"):
      val endpoints = Seq(
        keg.Endpoint(
          "/set-flash", Seq(keg.Accept.Method("GET")),
          invoke = (req: keg.Request) =>
            keg.Response(
              data = "Flash Set!",
              flash = Map("info" -> "This is a flash message")
            ),
          meta = keg.EndpointMeta()
        ),
        keg.Endpoint(
          "/get-flash", Seq(keg.Accept.Method("GET")),
          invoke = (req: keg.Request) => {
            val flashMsg = req.flash.get("info").getOrElse("no-flash")
            keg.Response(
              data = s"Flash Message: $flashMsg"
            )
          },
          meta = keg.EndpointMeta()
        ),
        keg.Endpoint(
          "/redirect", Seq(keg.Accept.Method("GET")),
          invoke = (req: keg.Request) =>
            keg.Response(
              (),
              status = 302,
              headers = Seq("Location" -> "/get-flash"),
              flash = null // preserve existing flash
            ),
          meta = keg.EndpointMeta()
        )
      )

      withServer(endpoints): baseUrl =>
        val sess = requests.Session()

        val initialResponse = sess.get(s"$baseUrl/get-flash")
        assert(initialResponse.statusCode == 200)
        assert(initialResponse.text() == "Flash Message: no-flash")

        val setResponse = sess.get(s"$baseUrl/set-flash")
        assert(setResponse.statusCode == 200)

        val getResponse = sess.get(s"$baseUrl/get-flash")
        assert(getResponse.statusCode == 200)
        assert(getResponse.text() == "Flash Message: This is a flash message")

        val getResponseNoFlash = sess.get(s"$baseUrl/get-flash")
        assert(getResponseNoFlash.statusCode == 200)
        assert(getResponseNoFlash.text() == "Flash Message: no-flash")

        val sess2 = requests.Session()
        val redirectSetResponse = sess2.get(s"$baseUrl/set-flash")
        assert(redirectSetResponse.statusCode == 200)

        val redirectResponse = sess2.get(s"$baseUrl/redirect")
        assert(redirectResponse.statusCode == 200)
        assert(redirectResponse.text() == "Flash Message: This is a flash message")

    test("not found"):
      withServer(Seq()): baseUrl =>
        val response = requests.get(s"$baseUrl/unknown", check = false)
        assert(response.statusCode == 404)

    test("handleError"):
      val endpoints = Seq(
        keg.Endpoint("/hello", Seq(keg.Accept.Method("GET")), invoke = _ => keg.Response("hello"), meta = keg.EndpointMeta()),
        keg.Endpoint("/boom", Seq(keg.Accept.Method("GET")), invoke = _ => throw IllegalStateException("secret"), meta = keg.EndpointMeta())
      )

      test("default"):
        withServer(endpoints): baseUrl =>
          val notFound = requests.get(s"$baseUrl/unknown", check = false)
          assert(notFound.statusCode == 404)
          assert(notFound.text() == "No route for /unknown")

          val uncaught = requests.get(s"$baseUrl/boom", check = false)
          assert(uncaught.statusCode == 500)
          assert(uncaught.text() == "Internal Server Error")

      test("custom"):
        val errors = collection.mutable.ListBuffer.empty[Throwable]
        val server = keg.Server(
          endpoints = endpoints,
          listeners = Seq(keg.Listener.Http("::1", 0)),
          handleError = (req, error) =>
            errors.synchronized { errors += error }
            val code = error match
              case e: keg.HttpException => e.code
              case _ => 500
            keg.Response(s"error $code for ${req.path}", code)
        )
        server.start()
        try
          val baseUrl = s"http://[::1]:${server.serverPort()}"
          val notFound = requests.get(s"$baseUrl/unknown", check = false)
          assert(notFound.statusCode == 404)
          assert(notFound.text() == "error 404 for /unknown")

          val notAllowed = requests.post(s"$baseUrl/hello", check = false)
          assert(notAllowed.statusCode == 405)
          assert(notAllowed.text() == "error 405 for /hello")

          val uncaught = requests.get(s"$baseUrl/boom", check = false)
          assert(uncaught.statusCode == 500)
          assert(uncaught.text() == "error 500 for /boom")

          val causes = errors.synchronized(errors.toList).collect:
            case e: IllegalStateException => e.getMessage
          assert(causes == List("secret"))
        finally
          server.stop()

    test("custom not found"):
      val endpoints = Seq(
        keg.Endpoint(
          "/*", Seq(keg.Accept.Method("GET")),
          invoke = (req: keg.Request) =>
            keg.Response(
              data = "This is a custom 404 page",
              status = 404
            ),
          meta = keg.EndpointMeta()
        )
      )

      withServer(endpoints): baseUrl =>
        val response = requests.get(s"$baseUrl/unknown", check = false)
        assert(response.statusCode == 404)
        assert(response.text() == "This is a custom 404 page")

    test("custom method not allowed"):
      val endpoints = Seq(
        keg.Endpoint(
          "/hello", Seq(keg.Accept.AnyMethod),
          invoke = (req: keg.Request) =>
            keg.Response(
              data = "This method is not allowed here",
              status = 405
            ),
          meta = keg.EndpointMeta()
        )
      )

      withServer(endpoints): baseUrl =>
        val response = requests.post(s"$baseUrl/hello", check = false)
        assert(response.statusCode == 405)
        assert(response.text() == "This method is not allowed here")

    test("subpath endpoint"):
      val endpoints = Seq(
        keg.Endpoint(
          "/files/*", Seq(keg.Accept.Method("GET")),
          invoke = (req: keg.Request) => {
            val remainingPath = req.remainingPathSegments.mkString("/")
            keg.Response(
              data = s"Requested file path: $remainingPath"
            )
          },
          meta = keg.EndpointMeta()
        ),
        keg.Endpoint(
          "/foo/*", Seq(keg.Accept.Method("GET")),
          invoke = (req: keg.Request) => {
            val remainingPath = req.remainingPathSegments.mkString("/")
            keg.Response(
              data = s"Requested foo path: $remainingPath"
            )
          },
          meta = keg.EndpointMeta()
        )
      )

      withServer(endpoints): baseUrl =>
        val response = requests.get(s"$baseUrl/files/path/to/myfile.txt")
        assert(response.statusCode == 200)
        assert(response.text() == "Requested file path: path/to/myfile.txt")

        val response2 = requests.get(s"$baseUrl/foo/some/other/path")
        assert(response2.statusCode == 200)
        assert(response2.text() == "Requested foo path: some/other/path")

        val response3 = requests.get(s"$baseUrl/foo/")
        assert(response3.statusCode == 200)
        assert(response3.text() == "Requested foo path: ")

        val response4 = requests.get(s"$baseUrl/foo")
        assert(response4.statusCode == 200)
        assert(response4.text() == "Requested foo path: ")

    test("static resources"):
      val endpoints = Seq(
        keg.Endpoint(
          "/static/*", Seq(keg.Accept.Method("GET")),
          invoke = (req: keg.Request) =>
            keg.model.Static.directory(req, "/foo"),
          meta = keg.EndpointMeta()
        )
      )

      withServer(endpoints): baseUrl =>
        val response = requests.get(s"$baseUrl/static/a.txt", check = false)
        assert(response.statusCode == 404)

        val response2 = requests.get(s"$baseUrl/static/", check = false)
        assert(response2.statusCode == 404)

        val response3 = requests.get(s"$baseUrl/static", check = false)
        assert(response3.statusCode == 404)

        val response4 = requests.get(s"$baseUrl/static/../secret.txt", check = false)
        assert(response4.statusCode == 404)

        val response5 = requests.get(s"$baseUrl/static/bar/a.txt", check = false)
        assert(response5.statusCode == 200)
        assert(response5.text() == "hello, world\n")
        assert(response5.headers("content-type") == Seq("text/plain; charset=UTF-8"))

        val response6 = requests.get(s"$baseUrl/static/bar/b.png", check = false)
        assert(response6.statusCode == 200)
        assert(response6.headers("content-type") == Seq("image/png"))

        val response7 = requests.get(s"$baseUrl/static/bar/template.scala.html", check = false)
        assert(response7.statusCode == 200)
        assert(response7.headers("content-type") == Seq("text/html; charset=UTF-8"))

        val response8 = requests.get(s"$baseUrl/static/bar/file", check = false)
        assert(response8.statusCode == 200)
        assert(response8.headers("content-type") == Seq("application/octet-stream"))

        // a directory is not an asset (and its listing is not served)
        val response9 = requests.get(s"$baseUrl/static/bar", check = false)
        assert(response9.statusCode == 404)

        // the length is known up front: not chunked
        assert(response5.headers("content-length") == Seq("13"))


    test("static media types"):
      val endpoints = Seq(
        keg.Endpoint(
          "/static/*", Seq(keg.Accept.Method("GET")),
          invoke = (req: keg.Request) =>
            keg.Static.directory(req, "/foo", mimeTypes = keg.MimeTypes.ByExtension + ("txt" -> "text/x-custom")),
          meta = keg.EndpointMeta()
        )
      )

      withServer(endpoints): baseUrl =>
        assert(requests.get(s"$baseUrl/static/bar/a.txt").headers("content-type") == Seq("text/x-custom"))
        assert(requests.get(s"$baseUrl/static/bar/b.png").headers("content-type") == Seq("image/png"))

    test("static files"):
      val endpoints = Seq(
        keg.Endpoint(
          "/static/*", Seq(keg.Accept.Method("GET")),
          invoke = (req: keg.Request) =>
            val root = sys.env("MILL_WORKSPACE_ROOT")
              keg.model.Static.directory(req, s"$root/keg/test/resources/foo", from = keg.Static.Filesystem),
          meta = keg.EndpointMeta()
        )
      )

      withServer(endpoints): baseUrl =>
        val response = requests.get(s"$baseUrl/static/a.txt", check = false)
        assert(response.statusCode == 404)

        val response2 = requests.get(s"$baseUrl/static/", check = false)
        assert(response2.statusCode == 404)

        val response3 = requests.get(s"$baseUrl/static", check = false)
        assert(response3.statusCode == 404)

        val response4 = requests.get(s"$baseUrl/static/../secret.txt", check = false)
        assert(response4.statusCode == 404)

        val response5 = requests.get(s"$baseUrl/static/bar/a.txt", check = false)
        assert(response5.statusCode == 200)
        assert(response5.text() == "hello, world\n")
        assert(response5.headers("content-type") == Seq("text/plain; charset=UTF-8"))

        val response6 = requests.get(s"$baseUrl/static/bar/b.png", check = false)
        assert(response6.statusCode == 200)
        assert(response6.headers("content-type") == Seq("image/png"))

        val response7 = requests.get(s"$baseUrl/static/bar/template.scala.html", check = false)
        assert(response7.statusCode == 200)
        assert(response7.headers("content-type") == Seq("text/html; charset=UTF-8"))

        val response8 = requests.get(s"$baseUrl/static/bar/file", check = false)
        assert(response8.statusCode == 200)
        assert(response8.headers("content-type") == Seq("application/octet-stream"))

        // a directory is not an asset (and its listing is not served)
        val response9 = requests.get(s"$baseUrl/static/bar", check = false)
        assert(response9.statusCode == 404)

        // the length is known up front: not chunked
        assert(response5.headers("content-length") == Seq("13"))
