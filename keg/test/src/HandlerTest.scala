import utest.*
import java.nio.charset.StandardCharsets.US_ASCII

/** Handlers: applications that a server runs, several of them on one server. */
object HandlerTest extends TestSuite:

  /** A route at `path` that answers `text`. */
  def answer(path: String, text: String) =
    keg.Route(path, invoke = _ => keg.Response[keg.Data](text))

  /** An application with its own secret: `/login` starts a session, `/whoami`
    * tells whose it is.
    */
  def secret(seed: String): String = java.util.Base64.getEncoder.encodeToString((seed * 32).take(32).getBytes(US_ASCII))

  def site(name: String) = keg.Handler(
    Seq(
      answer("/", name),
      keg.Route("/login", invoke = _ => keg.Response[keg.Data]("ok", session = Map("user" -> s"$name-user"))),
      keg.Route("/whoami", invoke = req => keg.Response[keg.Data](req.session.getOrElse("user", "nobody")))
    ),
    debugMode = false,
    secrets = Seq(secret(name))
  )

  /** The host of a request, without port. */
  def host(req: keg.httpd.Request): Option[String] =
    req.headers().get("host").map(_.takeWhile(_ != ':').toLowerCase)

  val shop = site("shop")
  val blog = site("blog")

  val dispatch: (keg.httpd.Request, keg.httpd.Response) => Unit = (req, res) =>
    host(req) match
      case Some("shop.example.com") => shop(req, res)
      case Some("blog.example.com") => blog(req, res)
      case _ =>
        res.status(421)
        res.contentLength(0)
        res.body().close()

  def withServer[A](server: keg.Server)(f: Int => A): A =
    server.start()
    try f(server.serverPort())
    finally server.kill()

  /** Send a GET request, return the status, the headers (lowercase names) and
    * the body.
    */
  def get(port: Int, host: String, path: String, headers: String*): (Int, Seq[(String, String)], String) =
    val socket = java.net.Socket("127.0.0.1", port)
    try
      socket.setSoTimeout(10000)
      val lines = Seq(s"GET $path HTTP/1.1", s"Host: $host", "Connection: close") ++ headers ++ Seq("", "")
      socket.getOutputStream().write(lines.mkString("\r\n").getBytes(US_ASCII))
      socket.getOutputStream().flush()
      val in = java.io.BufferedReader(java.io.InputStreamReader(socket.getInputStream(), US_ASCII))
      val status = in.readLine().split(' ')(1).toInt
      val head = Iterator.continually(in.readLine()).takeWhile(l => l != null && l.nonEmpty).toSeq.map: l =>
        val i = l.indexOf(':')
        (l.substring(0, i).toLowerCase, l.substring(i + 1).trim)
      val body = Iterator.continually(in.read()).takeWhile(_ >= 0).map(_.toChar).mkString
      (status, head, body)
    finally socket.close()

  def listener = keg.Listener.Tcp("127.0.0.1", 0)

  val tests = Tests:
    test("several applications on one server, chosen by host"):
      withServer(new keg.Server(dispatch, Seq(listener))): port =>
        assert(get(port, "shop.example.com", "/")._3 == "shop")
        assert(get(port, "blog.example.com:443", "/")._3 == "blog")
        assert(get(port, "other.example.com", "/")._1 == 421)

    test("applications have their own secrets"):
      withServer(new keg.Server(dispatch, Seq(listener))): port =>
        val (_, headers, _) = get(port, "shop.example.com", "/login")
        val cookie = headers.collectFirst { case ("set-cookie", c) if c.startsWith("_session=") => c.takeWhile(_ != ';') }.get
        assert(get(port, "shop.example.com", "/whoami", s"Cookie: $cookie")._3 == "shop-user")
        // signed with the shop's secret: not a session for the blog
        assert(get(port, "blog.example.com", "/whoami", s"Cookie: $cookie")._3 == "nobody")

    test("a handler on an httpd server"):
      val server = keg.httpd.HttpServer(
        keg.Handler(Seq(answer("/", "hello")), debugMode = false, secrets = Seq(secret("x"))),
        Seq(listener)
      )
      server.start()
      try
        val port = server.boundAddresses.head.asInstanceOf[java.net.InetSocketAddress].getPort
        assert(get(port, "localhost", "/")._3 == "hello")
      finally server.kill()

    test("keg.Server(routes) and copy"):
      val server = keg.Server(Seq(answer("/", "hello")), debugMode = false, secrets = Seq(secret("x")))
      withServer(server.copy(listeners = Seq(listener))): port =>
        assert(get(port, "localhost", "/")._3 == "hello")
