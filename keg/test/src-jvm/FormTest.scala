import utest.*

object FormTest extends TestSuite:

  def withServer(endpoints: Seq[keg.Endpoint])(fn: String => Unit): Unit =
    val server = keg.Server(
      endpoints = endpoints,
      listeners = Seq(keg.Listener.Http("::1", 0)),
      debugMode = true
    )
    server.start()
    try
      fn(s"http://[::1]:${server.serverPort()}")
    finally
      server.stop()

  val tests = Tests:
    test("basic form derivation"):
      object app:
        @keg.post("/submit")
        def submitForm(form: keg.forms.FormData): keg.Response[keg.Data] =
          val name = form.fields("name")
          val value = form.fields("value")
          keg.Response(s"Hello, $name! Value is: $value")

        val routes = keg.routes()

      withServer(app.routes): url =>
        val response = requests.post(
          url = s"$url/submit",
          data = Map("name" -> "Alice", "value" -> "42")
        )
        assert(response.statusCode == 200)
        assert(response.text() == "Hello, Alice! Value is: 42")

    test("multipart"):
      object app:
        @keg.post("/submit")
        def submitForm(form: keg.forms.FormData): keg.Response[keg.Data] =
          val name = form.fields("name")
          val value = form.fields("value")
          keg.Response(s"Hello, $name! Value is: $value")

        val routes = keg.routes()

      withServer(app.routes): url =>
        val response = requests.post(
          url = s"$url/submit",
          data = requests.MultiPart(
            requests.MultiItem("name", "Bob"),
            requests.MultiItem("value", "42")
          )
        )
        assert(response.statusCode == 200)
        assert(response.text() == "Hello, Bob! Value is: 42")

    test("simple multipart reject upload"):
      object app:
        @keg.post("/submit")
        def submitForm(form: keg.forms.FormData): keg.Response[keg.Data] =
          val name = form.fields("name")
          val value = form.fields("value")
          keg.Response(s"Hello, $name! Value is: $value")

        val routes = keg.routes()

      withServer(app.routes): url =>
        val response = requests.post(
          url = s"$url/submit",
          data = requests.MultiPart(
            requests.MultiItem("name", "Bob"),
            requests.MultiItem("value", "42"),
            requests.MultiItem("file", "This should not be accepted.", filename = "test.txt")
          ),
          check = false
        )
        assert(response.statusCode == 400)

    test("file upload"):
      object app:
        @keg.post("/submit")
        def submitForm(form: keg.model.UploadFormData): keg.Response[keg.Data] =
          val name = form.fields("name")
          val file = form.files("file")
          val content = java.nio.file.Files.readString(file.path)
          keg.Response(s"Hello, $name! File content is: $content")

        val routes = keg.routes()

      withServer(app.routes): url =>
        val response = requests.post(
          url = s"$url/submit",
          data = requests.MultiPart(
            requests.MultiItem("name", "Charlie"),
            requests.MultiItem("file", "This is the file content.", filename = "test.txt")
          )
        )
        assert(response.statusCode == 200)
        assert(response.text() == "Hello, Charlie! File content is: This is the file content.")

    test("uploaded files are deleted once the request is done"):
      val paths = java.util.concurrent.LinkedBlockingQueue[java.nio.file.Path]()
      object app:
        // streams the upload back: it must still exist while the response is sent
        @keg.post("/echo")
        def echo(form: keg.model.UploadFormData): keg.Response[keg.Data] =
          val path = form.files("file").path
          paths.put(path)
          keg.Response(new keg.Data:
            def headers = Seq("content-type" -> "text/plain")
            def contentLength = None
            def write(out: java.io.OutputStream) =
              java.nio.file.Files.copy(path, out)
          )

        val routes = keg.routes()

      withServer(app.routes): url =>
        val response = requests.post(
          url = s"$url/echo",
          data = requests.MultiPart(
            requests.MultiItem("file", "This is the file content.", filename = "test.txt")
          )
        )
        assert(response.text() == "This is the file content.")
        val path = paths.poll(10, java.util.concurrent.TimeUnit.SECONDS)
        var i = 0
        while java.nio.file.Files.exists(path) && i < 100 do
          Thread.sleep(10)
          i += 1
        assert(!java.nio.file.Files.exists(path))
