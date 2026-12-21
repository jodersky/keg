package keg.httpd

import keg.httpd.TlsTest.{describe, withTlsServer, TlsClient}
import utest.*
import java.nio.file.{Files, Path}
import java.security.{GeneralSecurityException, KeyStore}
import java.security.cert.{CertificateFactory, X509Certificate}
import javax.net.ssl.*

/** [[Tls.Files]]: credentials from PEM files, reloaded when they change. */
object TlsFilesTest extends TestSuite:

  private def resource(name: String): Array[Byte] =
    getClass.getResourceAsStream(s"/tls/$name").readAllBytes()

  /** A new directory with the given test credentials (see examples/tls/creds). */
  private def dir(names: String*): Path =
    val d = Files.createTempDirectory("httpd-tls-files")
    for n <- names do Files.write(d.resolve(n), resource(n))
    d

  /** A client that trusts `ca`, and presents `cert` if given. A new context,
    * so that no session is resumed: every handshake checks the certificate.
    */
  private def client(ca: String, cert: Option[(String, String)] = None): SSLContext =
    trusting(Seq(ca), cert)

  private def trusting(trusted: Seq[String], cert: Option[(String, String)] = None): SSLContext =
    val cas = KeyStore.getInstance("PKCS12")
    cas.load(null, null)
    for ca <- trusted do
      cas.setCertificateEntry(ca, CertificateFactory.getInstance("X.509")
        .generateCertificate(java.io.ByteArrayInputStream(resource(ca))))
    val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm)
    tmf.init(cas)
    val c = SSLContext.getInstance("TLS")
    c.init(clientKeyManagers(cert), tmf.getTrustManagers, null)
    c

  private def clientKeyManagers(cert: Option[(String, String)]): Array[KeyManager] | Null =
    cert match
      case None => null
      case Some((key, crt)) =>
        val pem = String(resource(key), "US-ASCII").replaceAll("-----[A-Z ]+-----", "").replaceAll("\\s", "")
        val pk = java.security.KeyFactory.getInstance("EC")
          .generatePrivate(java.security.spec.PKCS8EncodedKeySpec(java.util.Base64.getDecoder.decode(pem)))
        val ks = KeyStore.getInstance("PKCS12")
        ks.load(null, null)
        val c = CertificateFactory.getInstance("X.509").generateCertificate(java.io.ByteArrayInputStream(resource(crt)))
        ks.setKeyEntry("key", pk, Array.emptyCharArray, Array(c))
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm)
        kmf.init(ks, Array.emptyCharArray)
        kmf.getKeyManagers

  /** The response headers of a request, and the certificates the server sent. */
  private def get(port: Int, context: SSLContext): (Map[String, String], Seq[X509Certificate]) =
    val c = TlsClient(port, context)
    try
      c.send("GET / HTTP/1.1\r\nhost: x\r\n\r\n")
      val (status, headers, _) = c.readResponse()
      assert(status == "HTTP/1.1 200 OK")
      (headers, c.socket.getSession.getPeerCertificates.toSeq.map(_.asInstanceOf[X509Certificate]))
    finally c.close()

  private def subject(cert: X509Certificate) = cert.getSubjectX500Principal.getName

  /** The subject of the certificate the server sends for `sni` (no SNI if
    * `None`: Java sends none for an IP address).
    */
  private def served(port: Int, sni: Option[String]): String =
    val socket = trusting(Seq("server-ca.crt", "client-ca.crt")).getSocketFactory
      .createSocket("127.0.0.1", port).asInstanceOf[SSLSocket]
    try
      for name <- sni do
        val p = socket.getSSLParameters
        p.setServerNames(java.util.List.of(SNIHostName(name)))
        socket.setSSLParameters(p)
      socket.startHandshake()
      subject(socket.getSession.getPeerCertificates.head.asInstanceOf[X509Certificate])
    finally socket.close()

  /** Poll `f` until it succeeds, or fail after 10 seconds. */
  private def eventually[A](f: => A): A =
    val deadline = System.nanoTime() + 10_000_000_000L
    var result: Option[A] = None
    while result.isEmpty do
      try result = Some(f)
      catch
        case e: Throwable =>
          if System.nanoTime() > deadline then throw e
          Thread.sleep(50)
    result.get

  /** Replace `name` in `d` with the test credential `from`, atomically. */
  private def replace(d: Path, name: String, from: String): Unit =
    val tmp = d.resolve(s".$name.tmp")
    Files.write(tmp, resource(from))
    Files.move(tmp, d.resolve(name), java.nio.file.StandardCopyOption.ATOMIC_MOVE)

  val tests = Tests:

    test("serves the files"):
      val d = dir("server.key", "server.crt")
      withTlsServer(describe, Tls.Files(d.resolve("server.key"), d.resolve("server.crt"))): port =>
        val (headers, certs) = get(port, client("server-ca.crt"))
        assert(headers("x-peer") == "none")
        assert(certs.map(subject) == Seq("CN=localhost"))

    test("certificate chain"):
      val d = dir("server.key")
      Files.write(d.resolve("chain.crt"), resource("server.crt") ++ "\n".getBytes ++ resource("server-ca.crt"))
      withTlsServer(describe, Tls.Files(d.resolve("server.key"), d.resolve("chain.crt"))): port =>
        val (_, certs) = get(port, client("server-ca.crt"))
        assert(certs.map(subject) == Seq("CN=localhost", "CN=server-ca"))

    test("identities are chosen by SNI"):
      // client.crt has no SAN: its name is its CN, "client"
      val d = dir("server.key", "server.crt", "client.key", "client.crt")
      val server = Tls.Identity(d.resolve("server.key"), d.resolve("server.crt"))
      val client = Tls.Identity(d.resolve("client.key"), d.resolve("client.crt"))
      withTlsServer(describe, Tls.Files(Seq(server, client))): port =>
        assert(served(port, Some("localhost")) == "CN=localhost")
        assert(served(port, Some("client")) == "CN=client")
        // no match, or no SNI: the first identity
        assert(served(port, Some("other.example")) == "CN=localhost")
        assert(served(port, None) == "CN=localhost")
      withTlsServer(describe, Tls.Files(Seq(client, server))): port =>
        assert(served(port, Some("localhost")) == "CN=localhost")
        assert(served(port, Some("other.example")) == "CN=client")
        assert(served(port, None) == "CN=client")

    test("client CAs"):
      val d = dir("server.key", "server.crt", "server-ca.crt", "client-ca.crt")
      val files = Tls.Files(
        d.resolve("server.key"), d.resolve("server.crt"),
        clientCas = Seq(d.resolve("server-ca.crt"), d.resolve("client-ca.crt")),
        clientAuth = ClientAuth.Required
      )
      withTlsServer(describe, files): port =>
        val (headers, _) = get(port, client("server-ca.crt", Some("client.key" -> "client.crt")))
        assert(headers("x-peer") == "CN=client")
        // without a certificate, the handshake fails
        assertThrows[java.io.IOException](get(port, client("server-ca.crt")))

    test("reload"):
      val d = dir("server.key", "server.crt")
      withTlsServer(describe, Tls.Files(d.resolve("server.key"), d.resolve("server.crt"))): port =>
        assert(get(port, client("server-ca.crt"))._2.map(subject) == Seq("CN=localhost"))

        // only the certificate: it doesn't match the key, the previous
        // credentials are kept
        replace(d, "server.crt", "client.crt")
        Thread.sleep(500)
        assert(get(port, client("server-ca.crt"))._2.map(subject) == Seq("CN=localhost"))

        // and the key: the new credentials are used
        replace(d, "server.key", "client.key")
        val certs = eventually(get(port, client("client-ca.crt"))._2)
        assert(certs.map(subject) == Seq("CN=client"))

    test("reload with several identities"):
      val d = dir("server.key", "server.crt", "client.key", "client.crt")
      Files.write(d.resolve("other.key"), resource("server.key"))
      Files.write(d.resolve("other.crt"), resource("server.crt"))
      val files = Tls.Files(Seq(
        Tls.Identity(d.resolve("client.key"), d.resolve("client.crt")),
        Tls.Identity(d.resolve("other.key"), d.resolve("other.crt"))
      ))
      withTlsServer(describe, files): port =>
        assert(served(port, Some("localhost")) == "CN=localhost")
        // the second identity becomes another "client": no identity for
        // localhost is left, it falls back to the first
        replace(d, "other.key", "client.key")
        replace(d, "other.crt", "client.crt")
        eventually(assert(served(port, Some("localhost")) == "CN=client"))

    test("invalid files fail start"):
      def start(files: Tls.Files): Throwable =
        val server = HttpServer(describe, Seq(Listener.Tcp("127.0.0.1", 0, tls = Some(files))))
        try
          server.start()
          server.kill()
          throw java.lang.AssertionError("started")
        catch case e: Exception => e

      val d = dir("server.key", "server.crt", "client.crt")
      test("missing"):
        val e = start(Tls.Files(d.resolve("nope.key"), d.resolve("server.crt")))
        assert(e.isInstanceOf[java.nio.file.NoSuchFileException])
      test("mismatch"):
        val e = start(Tls.Files(d.resolve("server.key"), d.resolve("client.crt")))
        assert(e.isInstanceOf[GeneralSecurityException], e.getMessage.contains("doesn't match"))
      test("no certificate"):
        val e = start(Tls.Files(d.resolve("server.key"), d.resolve("server.key")))
        assert(e.getMessage.contains("no certificate"))
      test("PKCS#1 key"):
        Files.writeString(d.resolve("ec.key"), "-----BEGIN EC PRIVATE KEY-----\nAAAA\n-----END EC PRIVATE KEY-----\n")
        val e = start(Tls.Files(d.resolve("ec.key"), d.resolve("server.crt")))
        assert(e.getMessage.contains("openssl pkcs8 -topk8 -nocrypt"))

    test("validation"):
      val d = dir("server.key", "server.crt", "client-ca.crt")
      val (key, crt) = (d.resolve("server.key"), d.resolve("server.crt"))
      val identity = Seq(Tls.Identity(key, crt))
      assertThrows[IllegalArgumentException](Tls.Files(identity, clientAuth = ClientAuth.Required))
      assertThrows[IllegalArgumentException](Tls.Files(identity, clientCas = Seq(d.resolve("client-ca.crt"))))
      assertThrows[IllegalArgumentException](Tls.Files(key, crt, Seq.empty, ClientAuth.Requested))
      assertThrows[IllegalArgumentException](Tls.Files(Seq.empty))
