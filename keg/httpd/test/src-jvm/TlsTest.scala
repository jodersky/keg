package keg.httpd

import keg.httpd.io.*
import keg.httpd.ServerTest.{echo, RawClient}
import keg.httpd.websocket.{WebSocket, WsMessage}
import keg.httpd.websocket.WebSocketTest.Recording
import keg.httpd.websocket.JdkClientTest.Listener as WsListener
import utest.*
import java.io.{InputStream, OutputStream}
import java.net.{InetSocketAddress, Socket, URI}
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets.{ISO_8859_1, UTF_8}
import java.nio.file.{Files, StandardOpenOption}
import java.security.KeyStore
import java.security.cert.{CertificateFactory, X509Certificate}
import java.util.concurrent.{CountDownLatch, LinkedBlockingQueue, TimeUnit}
import java.nio.ByteBuffer
import javax.net.ssl.*
import scala.concurrent.duration.*

object TlsTest extends TestSuite:

  // --- credentials, see examples/tls/creds -------------------------------------

  private def resource(name: String): Array[Byte] =
    getClass.getResourceAsStream(s"/tls/$name").readAllBytes()

  private def cert(name: String): X509Certificate =
    CertificateFactory.getInstance("X.509")
      .generateCertificate(java.io.ByteArrayInputStream(resource(name)))
      .asInstanceOf[X509Certificate]

  private def keyManagers(key: String, crt: String): Array[KeyManager] =
    val pem = new String(resource(key), US_ASCII)
      .replaceAll("-----[A-Z ]+-----", "")
      .replaceAll("\\s", "")
    val spec = java.security.spec.PKCS8EncodedKeySpec(java.util.Base64.getDecoder.decode(pem))
    val pk = java.security.KeyFactory.getInstance("EC").generatePrivate(spec)
    val ks = KeyStore.getInstance("PKCS12")
    ks.load(null, null)
    ks.setKeyEntry("key", pk, Array.emptyCharArray, Array(cert(crt)))
    val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm)
    kmf.init(ks, Array.emptyCharArray)
    kmf.getKeyManagers

  private def trustManagers(ca: String): Array[TrustManager] =
    val ks = KeyStore.getInstance("PKCS12")
    ks.load(null, null)
    ks.setCertificateEntry("ca", cert(ca))
    val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm)
    tmf.init(ks)
    tmf.getTrustManagers

  private val US_ASCII = java.nio.charset.StandardCharsets.US_ASCII

  val serverContext: SSLContext =
    val c = SSLContext.getInstance("TLS")
    c.init(keyManagers("server.key", "server.crt"), trustManagers("client-ca.crt"), null)
    c

  def clientContext(withCert: Boolean = false): SSLContext =
    val c = SSLContext.getInstance("TLS")
    c.init(if withCert then keyManagers("client.key", "client.crt") else null, trustManagers("server-ca.crt"), null)
    c

  // --- server and clients -------------------------------------------------------

  def withTlsServer[A](
    handler: (Request, Response) => Unit = echo,
    tls: Tls = Tls.Context(serverContext),
    config: ServerConfig = ServerConfig()
  )(f: Int => A): A =
    val server = HttpServer(handler, Seq(Listener.Tcp("127.0.0.1", 0, tls = Some(tls))), config)
    server.start()
    try f(server.boundAddresses.head.asInstanceOf[InetSocketAddress].getPort)
    finally
      server.kill()
      assert(server.awaitTermination(5.seconds))

  class TlsClient(port: Int, context: SSLContext = clientContext(), protocols: Seq[String] = Nil) extends RawClient:
    val socket = context.getSocketFactory.createSocket("127.0.0.1", port).asInstanceOf[SSLSocket]
    socket.setSoTimeout(5000)
    if protocols.nonEmpty then
      val p = socket.getSSLParameters
      p.setApplicationProtocols(protocols.toArray)
      socket.setSSLParameters(p)
    val in: InputStream = socket.getInputStream
    val out: OutputStream = socket.getOutputStream
    def close(): Unit = socket.close()

  def https(port: Int, path: String = "/") = URI.create(s"https://127.0.0.1:$port$path")

  /** Echo, plus a description of the TLS session. */
  val describe: (Request, Response) => Unit = (req, res) =>
    req.tlsSession() match
      case Some(s) =>
        res.header("x-protocol", s.getProtocol)
        val peer =
          try s.getPeerCertificates.head.asInstanceOf[X509Certificate].getSubjectX500Principal.getName
          catch case _: SSLPeerUnverifiedException => "none"
        res.header("x-peer", peer)
      case None => res.header("x-protocol", "none")
    echo(req, res)

  /** A socket whose writes block, once `block` is set, until it is closed:
    * like a socket whose send buffer is full, because the peer doesn't read.
    */
  class Blockable(real: StreamSocket) extends StreamSocket:
    @volatile var block = false
    @volatile var blocked = false
    private val closed = CountDownLatch(1)
    private def hold(): Nothing =
      blocked = true
      closed.await()
      throw new java.io.IOException("socket closed")
    def remoteAddress = real.remoteAddress
    def read(b: Array[Byte], off: Int, len: Int): Int = real.read(b, off, len)
    def write(b: Array[Byte], off: Int, len: Int): Int = if block then hold() else real.write(b, off, len)
    def write(bufs: Array[ByteBuffer], off: Int, len: Int): Long = if block then hold() else real.write(bufs, off, len)
    def sendFile(file: FileChannel, position: Long, count: Long): Long = real.sendFile(file, position, count)
    def shutdownInput(): Unit = real.shutdownInput()
    def shutdownOutput(): Unit = real.shutdownOutput()
    def close(): Unit =
      closed.countDown()
      real.close()

  /** `openssl s_client`, driven by a test. `-msg` prints the TLS messages it
    * sends (>>>) and receives (<<<).
    */
  class SClient(port: Int):
    private val ca = Files.createTempFile("httpd-test", ".crt")
    Files.write(ca, resource("server-ca.crt"))
    val proc = ProcessBuilder(
      "openssl", "s_client", "-connect", s"127.0.0.1:$port", "-CAfile", ca.toString,
      "-servername", "localhost", "-crlf", "-msg"
    ).redirectErrorStream(true).start()
    private val output = new StringBuffer
    Thread.ofVirtual().start: () =>
      val in = proc.getInputStream
      val buf = new Array[Byte](4096)
      var n = in.read(buf)
      while n >= 0 do
        output.append(new String(buf, 0, n, ISO_8859_1))
        n = in.read(buf)

    def send(s: String): Unit =
      proc.getOutputStream.write(s.getBytes(ISO_8859_1))
      proc.getOutputStream.flush()

    /** Wait until the output contains `text`. */
    def await(text: String): Unit =
      val deadline = System.nanoTime() + 10_000_000_000L
      while !output.toString.contains(text) && System.nanoTime() < deadline do Thread.sleep(20)
      assert(output.toString.contains(text) || { println(output); false })

    def lines: Seq[String] = output.toString.linesIterator.toSeq

    def close(): Unit =
      proc.destroy()
      proc.waitFor(10, TimeUnit.SECONDS)
      Files.deleteIfExists(ca)

  val tests = Tests:

    test("http client"):
      withTlsServer(describe, config = ServerConfig(maxBodySize = 10L * 1024 * 1024)): port =>
        // HTTP/2 has tests of its own, see Http2Test
        val client = HttpClient.newBuilder().sslContext(clientContext())
          .version(HttpClient.Version.HTTP_1_1).build()
        val get = client.send(HttpRequest.newBuilder(https(port, "/a")).build(), HttpResponse.BodyHandlers.ofString())
        assert(get.statusCode == 200)
        assert(get.version == HttpClient.Version.HTTP_1_1)
        assert(get.headers.firstValue("x-target").get == "/a")
        assert(get.headers.firstValue("x-protocol").get == "TLSv1.3")
        assert(get.headers.firstValue("x-peer").get == "none")

        val big = "x" * 1_000_000
        val post = client.send(
          HttpRequest.newBuilder(https(port)).POST(HttpRequest.BodyPublishers.ofString(big)).build(),
          HttpResponse.BodyHandlers.ofString()
        )
        assert(post.body == big)

    test("TLS 1.2"):
      withTlsServer(describe, Tls.Context(serverContext, configure = _.setProtocols(Array("TLSv1.2")))): port =>
        val c = TlsClient(port)
        c.send("GET / HTTP/1.1\r\nhost: x\r\n\r\n")
        assert(c.readResponse()._2("x-protocol") == "TLSv1.2")
        c.close()

    test("keep-alive and pipelining"):
      withTlsServer(): port =>
        val c = TlsClient(port)
        c.send(
          "POST /1 HTTP/1.1\r\nhost: x\r\ncontent-length: 3\r\n\r\nabc" +
            "GET /2 HTTP/1.1\r\nhost: x\r\n\r\n"
        )
        val (s1, h1, b1) = c.readResponse()
        assert(s1 == "HTTP/1.1 200 OK" && h1("x-target") == "/1" && b1 == "abc")
        assert(c.readResponse()._2("x-target") == "/2")
        c.send("GET /3 HTTP/1.1\r\nhost: x\r\nconnection: close\r\n\r\n")
        assert(c.readResponse()._2("x-target") == "/3")
        assert(c.closed)

    test("large bodies"):
      withTlsServer(config = ServerConfig(maxBodySize = 10L * 1024 * 1024)): port =>
        val big = Array.tabulate[Byte](3_000_000)(i => (i * 31).toByte)
        val c = TlsClient(port)
        c.send(s"POST / HTTP/1.1\r\nhost: x\r\nconnection: close\r\ncontent-length: ${big.length}\r\n\r\n")
        c.out.write(big)
        c.out.flush()
        val (_, _, body) = c.readResponse(readAhead = true)
        assert(java.util.Arrays.equals(body.getBytes(ISO_8859_1), big))

    test("file"):
      val size = 3 * 1024 * 1024 + 17
      val path = Files.createTempFile("httpd-test", ".bin")
      try
        val data = new Array[Byte](size)
        java.util.Random(42).nextBytes(data)
        Files.write(path, data)
        val handler: (Request, Response) => Unit = (req, res) =>
          val fc = FileChannel.open(path, StandardOpenOption.READ)
          try
            res.contentLength(size)
            val out = res.body()
            out.transferFrom(fc, 0, size)
            out.close()
          finally fc.close()
        withTlsServer(handler): port =>
          val c = TlsClient(port)
          c.send("GET / HTTP/1.1\r\nhost: x\r\n\r\n")
          val (_, _, body) = c.readResponse()
          assert(java.util.Arrays.equals(body.getBytes(ISO_8859_1), data))
      finally Files.delete(path)

    test("client certificates"):
      test("requested"):
        withTlsServer(describe, Tls.Context(serverContext, ClientAuth.Requested)): port =>
          val anonymous = TlsClient(port)
          anonymous.send("GET / HTTP/1.1\r\nhost: x\r\n\r\n")
          assert(anonymous.readResponse()._2("x-peer") == "none")
          val known = TlsClient(port, clientContext(withCert = true))
          known.send("GET / HTTP/1.1\r\nhost: x\r\n\r\n")
          assert(known.readResponse()._2("x-peer") == "CN=client")
      test("required"):
        withTlsServer(describe, Tls.Context(serverContext, ClientAuth.Required)): port =>
          val known = TlsClient(port, clientContext(withCert = true))
          known.send("GET / HTTP/1.1\r\nhost: x\r\n\r\n")
          assert(known.readResponse()._2("x-peer") == "CN=client")
          val anonymous = TlsClient(port)
          // TLS 1.3: the client's handshake completes before the server
          // checks its certificate; the failure shows on the first read, or
          // on the first write if the server has already closed
          val e = assertThrows[java.io.IOException]:
            anonymous.send("GET / HTTP/1.1\r\nhost: x\r\n\r\n")
            anonymous.readResponse()
          e match
            case _: SSLException => assert(e.getMessage.contains("certificate_required"))
            case _ => assert(e.isInstanceOf[java.net.SocketException])

    test("handshake failures"):
      test("ALPN without a protocol we speak"):
        withTlsServer(): port =>
          val c = TlsClient(port, protocols = Seq("spdy/3"))
          val e = assertThrows[SSLException](c.socket.startHandshake())
          assert(e.getMessage.contains("no_application_protocol"))
      test("plain HTTP"):
        withTlsServer(): port =>
          val s = Socket("127.0.0.1", port)
          s.setSoTimeout(5000)
          s.getOutputStream.write("GET / HTTP/1.1\r\nhost: x\r\n\r\n".getBytes(ISO_8859_1))
          // an alert or nothing, then the end
          s.getInputStream.readAllBytes()
          s.close()
      test("timeout"):
        withTlsServer(config = ServerConfig(headerTimeout = 200.millis)): port =>
          val s = Socket("127.0.0.1", port)
          s.setSoTimeout(5000)
          val start = System.nanoTime()
          assert(s.getInputStream.read() == -1)
          val millis = (System.nanoTime() - start) / 1_000_000
          assert(millis >= 150 && millis < 3000)
          s.close()
      test("the server goes on"):
        withTlsServer(): port =>
          val bad = TlsClient(port, protocols = Seq("spdy/3"))
          assertThrows[SSLException](bad.socket.startHandshake())
          val c = TlsClient(port)
          c.send("GET /ok HTTP/1.1\r\nhost: x\r\n\r\n")
          assert(c.readResponse()._2("x-target") == "/ok")

    test("websockets"):
      // a reader thread and writes from the handler, at the same time
      val r = Recording()()
      withTlsServer(r.handler): port =>
        val l = WsListener()
        val ws = HttpClient.newBuilder().sslContext(clientContext()).build()
          .newWebSocketBuilder()
          .buildAsync(URI.create(s"wss://127.0.0.1:$port/"), l)
          .get(10, TimeUnit.SECONDS)
        for i <- 1 to 50 do ws.sendText(s"message $i", true).get()
        for i <- 1 to 50 do assert(l.next() == s"message $i")
        val big = "y" * 200_000
        ws.sendText(big, true).get()
        assert(l.next() == big)
        ws.sendClose(1000, "bye").get()
        assert(l.next() == (1000, ""))
        assert(r.result() == WsMessage.Closed(1000, "bye"))

    test("a write made while reading can't block forever"):
      // TLS 1.2: the server answers the client's close_notify while reading.
      // The client doesn't read, so that write blocks; the read guard must
      // still end it, or the connection is held forever.
      val (serverNet, clientNet) = TestSockets.pair()
      val net = Blockable(serverNet)
      val serverEngine = serverContext.createSSLEngine()
      serverEngine.setUseClientMode(false)
      serverEngine.setEnabledProtocols(Array("TLSv1.2"))
      val clientEngine = clientContext().createSSLEngine("localhost", 0)
      clientEngine.setUseClientMode(true)
      val server = TlsSocket(net, serverEngine)
      val client = TlsSocket(clientNet, clientEngine)
      val guard = IoGuard("read", () => server.shutdownInput())
      val watchdog = Watchdog(5.millis)
      watchdog.register(guard)
      try
        val clientHandshake = Thread.ofVirtual().start(() => client.handshake())
        server.handshake()
        clientHandshake.join()
        net.block = true
        client.shutdownOutput() // close_notify

        guard.setDeadline(System.nanoTime() + 100_000_000L)
        val result = LinkedBlockingQueue[Any]()
        Thread.ofVirtual().start: () =>
          result.put(
            try guard.guard(0)(server.read(new Array[Byte](100), 0, 100))
            catch case e: Throwable => e
          )
        val r = result.poll(5, TimeUnit.SECONDS)
        assert(net.blocked) // the server did try to answer
        assert(r.isInstanceOf[java.net.SocketTimeoutException])
      finally
        watchdog.stop()
        client.close()
        server.close()

    test("close_notify"):
      val CloseNotify = "<<< TLS 1.3, Alert [length 0002], warning close_notify"
      test("when a response ends the connection"):
        // the body of an HTTP/1.0 response without length ends with the
        // connection: close_notify tells the end from a truncation
        withTlsServer(): port =>
          val c = SClient(port)
          try
            c.send("GET / HTTP/1.0\nhost: x\n\n")
            c.await(CloseNotify)
          finally c.close()
      test("when the server stops"):
        val server = HttpServer(echo, Seq(Listener.Tcp("127.0.0.1", 0, tls = Some(Tls.Context(serverContext)))))
        server.start()
        try
          val c = SClient(server.boundAddresses.head.asInstanceOf[InetSocketAddress].getPort)
          try
            c.send("GET /1 HTTP/1.1\nhost: x\n\n")
            c.await("x-target: /1")
            server.stop() // the connection is idle
            c.await(CloseNotify)
          finally c.close()
          assert(server.awaitTermination(5.seconds))
        finally server.kill()

    test("key update"):
      // TLS 1.3: the client asks for a key update while the server waits for
      // a request; the server answers it from its reading side
      withTlsServer(): port =>
        val c = SClient(port)
        try
          c.send("GET /1 HTTP/1.1\nhost: x\n\n")
          c.await("x-target: /1")
          c.send("K\n") // s_client: send a key update, asking for one back
          c.await(">>> TLS 1.3, Handshake [length 0005], KeyUpdate")
          c.await("<<< TLS 1.3, Handshake [length 0005], KeyUpdate")
          c.send("GET /2 HTTP/1.1\nhost: x\n\n")
          c.await("x-target: /2") // the new keys work both ways
        finally c.close()

    test("timeouts"):
      test("header"):
        withTlsServer(config = ServerConfig(headerTimeout = 200.millis)): port =>
          val c = TlsClient(port)
          c.send("GET / HTTP/1.1\r\nhost: x\r\n")
          assert(c.readResponse()._1 == "HTTP/1.1 408 Request Timeout")
      test("body"):
        withTlsServer(config = ServerConfig(bodyTimeout = 200.millis)): port =>
          val c = TlsClient(port)
          c.send("POST / HTTP/1.1\r\nhost: x\r\ncontent-length: 10\r\n\r\nabc")
          assert(c.readResponse()._1 == "HTTP/1.1 408 Request Timeout")
