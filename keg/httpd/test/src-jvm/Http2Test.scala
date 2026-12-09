package keg.httpd

import keg.httpd.ServerTest.{echo, port, withServer}
import keg.httpd.TlsTest.{clientContext, https, withTlsServer}
import utest.*
import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.{Callable, Executors}
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

object Http2Test extends TestSuite:

  /** Run curl, returning its output (headers and body). */
  def curl(args: String*): String =
    val p = ProcessBuilder(("curl" +: "-sS" +: "--max-time" +: "10" +: args)*)
      .redirectErrorStream(true)
      .start()
    val out = new String(p.getInputStream.readAllBytes(), UTF_8)
    p.waitFor()
    out

  val hasCurl: Boolean =
    try curl("--version").contains("nghttp2")
    catch case _: java.io.IOException => false

  /** The JDK's client, which speaks HTTP/2 over TLS only. */
  def client(): HttpClient =
    HttpClient.newBuilder()
      .version(HttpClient.Version.HTTP_2)
      .sslContext(clientContext())
      .connectTimeout(java.time.Duration.ofSeconds(5))
      .build()

  def get(c: HttpClient, uri: URI): HttpResponse[String] =
    c.send(HttpRequest.newBuilder(uri).timeout(java.time.Duration.ofSeconds(10)).build(),
      HttpResponse.BodyHandlers.ofString())

  def post(c: HttpClient, uri: URI, body: Array[Byte]): HttpResponse[Array[Byte]] =
    c.send(
      HttpRequest.newBuilder(uri).timeout(java.time.Duration.ofSeconds(10))
        .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build(),
      HttpResponse.BodyHandlers.ofByteArray()
    )

  val tests = Tests:

    test("prior knowledge"):
      if !hasCurl then "skipped: no curl with HTTP/2"
      else
        withServer(): server =>
          val url = s"http://127.0.0.1:${server.port}/hello?x=1"
          val out = curl("-i", "--http2-prior-knowledge", "-d", "ping", url)
          assert(out.startsWith("HTTP/2 200"))
          assert(out.contains("x-method: POST"))
          assert(out.contains("x-target: /hello?x=1"))
          assert(out.endsWith("\r\n\r\nping"))

    test("several requests on one connection"):
      if !hasCurl then "skipped: no curl with HTTP/2"
      else
        withServer(): server =>
          val url = s"http://127.0.0.1:${server.port}/"
          val h2 = Seq("--http2-prior-knowledge", "-v")
          val out = curl(
            (h2 ++ Seq("-d", "a", url, "--next") ++ h2 ++ Seq("-d", "b", url, "--next") ++ h2 ++
              Seq("-d", "c", url))*
          )
          // one connection, three streams
          assert(out.linesIterator.count(_.contains("Reusing existing")) == 2)
          assert(out.contains("[5] OPENED stream"))
          assert(out.linesIterator.count(_.startsWith("< HTTP/2 200")) == 3)
          assert(out.contains("a") && out.contains("b") && out.contains("c"))

    test("ALPN"):
      withTlsServer(): port =>
        val c = client()
        val r = get(c, https(port, "/x"))
        assert(r.statusCode == 200)
        assert(r.version == HttpClient.Version.HTTP_2)
        assert(r.headers.firstValue("x-target").get == "/x")

    test("large bodies, both ways"):
      // more than the windows (64 KiB by default for the client, 256 KiB and
      // 1 MiB for the server)
      withTlsServer(config = ServerConfig(maxBodySize = 10L * 1024 * 1024)): port =>
        val c = client()
        val body = Array.tabulate[Byte](3 * 1024 * 1024)(i => (i * 31).toByte)
        val r = post(c, https(port), body)
        assert(r.statusCode == 200)
        assert(r.version == HttpClient.Version.HTTP_2)
        assert(java.util.Arrays.equals(r.body, body))

    test("concurrent streams"):
      withTlsServer(): port =>
        val c = client()
        val pool = Executors.newVirtualThreadPerTaskExecutor()
        try
          val tasks = (1 to 50).map: i =>
            pool.submit((() => post(c, https(port, s"/$i"), s"body $i".getBytes(UTF_8))): Callable[HttpResponse[Array[Byte]]])
          for (t, i) <- tasks.zipWithIndex do
            val r = t.get()
            assert(r.version == HttpClient.Version.HTTP_2)
            assert(new String(r.body, UTF_8) == s"body ${i + 1}")
        finally pool.shutdown()
