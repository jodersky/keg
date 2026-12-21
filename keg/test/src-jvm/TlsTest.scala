import utest.*

object TlsTest extends TestSuite:

  def withServer(
    key: os.Path,
    cert: os.Path,
    clientCa: Option[os.Path]
  )(fn: String => Unit): Unit =
    val routes = Seq(
      keg.Route(
        "/hello", Seq(keg.Accept.Method("GET")),
        invoke = req =>
          val name = req.clientCertificate.map(_.subject).getOrElse("world")
          keg.Response(s"Hello, ${name}!")
      ),
      keg.Route(
        "/altnames", Seq(keg.Accept.Method("GET")),
        invoke = req =>
          val altNames = req.clientCertificate
            .map(_.altNames.map((t, v) => s"$t:$v").mkString(","))
            .getOrElse("")
          keg.Response(altNames)
      )
    )

    val server = keg.Server(
      routes = routes,
      listeners = Seq(keg.Listener.Tcp("::1", 0, tls = Some(keg.Tls.Files(
        key.toNIO, cert.toNIO,
        clientCas = clientCa.map(_.toNIO).toSeq,
        clientAuth = if clientCa.isDefined then keg.ClientAuth.Requested else keg.ClientAuth.Off
      ))))
    )
    server.start()
    try
      fn(s"https://[::1]:${server.serverPort()}")
    finally
      server.stop()
      server.awaitTermination()

  /** A client context: presents `key` and `cert` if given, and trusts `ca`
    * (nothing if `None`).
    */
  def clientContext(key: Option[(os.Path, os.Path)], ca: Option[os.Path]): javax.net.ssl.SSLContext =
    def x509(path: os.Path) = java.security.cert.CertificateFactory.getInstance("X.509")
      .generateCertificate(java.io.ByteArrayInputStream(os.read.bytes(path)))
    val keyManagers = key.map: (key, cert) =>
      val pem = os.read(key).replaceAll("-----[A-Z ]+-----", "").replaceAll("\\s", "")
      val pk = java.security.KeyFactory.getInstance("EC")
        .generatePrivate(java.security.spec.PKCS8EncodedKeySpec(java.util.Base64.getDecoder.decode(pem)))
      val ks = java.security.KeyStore.getInstance("PKCS12")
      ks.load(null, null)
      ks.setKeyEntry("key", pk, Array.emptyCharArray, Array(x509(cert)))
      val kmf = javax.net.ssl.KeyManagerFactory.getInstance(javax.net.ssl.KeyManagerFactory.getDefaultAlgorithm)
      kmf.init(ks, Array.emptyCharArray)
      kmf.getKeyManagers
    val trustManagers = ca match
      case None => Array.empty[javax.net.ssl.TrustManager] // trusts no server
      case Some(ca) =>
        val trusted = java.security.KeyStore.getInstance("PKCS12")
        trusted.load(null, null)
        trusted.setCertificateEntry("ca", x509(ca))
        val tmf = javax.net.ssl.TrustManagerFactory.getInstance(javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm)
        tmf.init(trusted)
        tmf.getTrustManagers
    val c = javax.net.ssl.SSLContext.getInstance("TLS")
    c.init(keyManagers.orNull, trustManagers, null)
    c

  val tmpDir = os.temp.dir()
  val serverCaKey = tmpDir / "ca-key.pem"
  val serverCaCert = tmpDir / "ca-cert.pem"
  val serverKey = tmpDir / "server-key.pem"
  val serverCert = tmpDir / "server-cert.pem"

  val clientCaKey = tmpDir / "client-ca-key.pem"
  val clientCaCert = tmpDir / "client-ca-cert.pem"
  val clientKey = tmpDir / "client-key.pem"
  val clientCert = tmpDir / "client-cert.pem"
  val clientP12 = tmpDir / "client.p12"

  // Generate server CA
  os.proc("openssl", "genpkey", "-algorithm", "EC", "-pkeyopt", "ec_paramgen_curve:prime256v1", "-out", serverCaKey).call()
  os.proc("openssl", "req", "-new", "-x509", "-key", serverCaKey, "-days", "3650", "-subj", "/CN=Test CA", "-addext", "subjectAltName=DNS:Test CA", "-out", serverCaCert).call()

  // Generate server cert
  os.proc("openssl", "genpkey", "-algorithm", "EC", "-pkeyopt", "ec_paramgen_curve:prime256v1", "-out", serverKey).call()
  os.proc("openssl", "req", "-new", "-key", serverKey, "-subj", "/CN=localhost", "-addext", "subjectAltName=DNS:localhost,IP:0:0:0:0:0:0:0:1", "-out", tmpDir / "server-csr.pem").call()
  os.proc("openssl", "x509", "-req", "-in", tmpDir / "server-csr.pem", "-CA", serverCaCert, "-CAkey", serverCaKey, "-copy_extensions", "copyall", "-days", "3650", "-out", serverCert).call()

  // Generate client CA
  os.proc("openssl", "genpkey", "-algorithm", "EC", "-pkeyopt", "ec_paramgen_curve:prime256v1", "-out", clientCaKey).call()
  os.proc("openssl", "req", "-new", "-x509", "-key", clientCaKey, "-days", "3650", "-subj", "/CN=Test Client CA", "-addext", "subjectAltName=DNS:Test Client CA", "-out", clientCaCert).call()

  // Generate client cert
  os.proc("openssl", "genpkey", "-algorithm", "EC", "-pkeyopt", "ec_paramgen_curve:prime256v1", "-out", clientKey).call()
  os.proc("openssl", "req", "-new", "-key", clientKey, "-subj", "/CN=Test Client", "-addext", "subjectAltName=DNS:Test Client", "-out", tmpDir / "client-csr.pem").call()
  os.proc("openssl", "x509", "-req", "-in", tmpDir / "client-csr.pem", "-CA", clientCaCert, "-CAkey", clientCaKey, "-copy_extensions", "copyall", "-days", "3650", "-out", clientCert).call()

  // client p12
  os.proc("openssl", "pkcs12", "-export", "-inkey", clientKey, "-in", clientCert, "-certfile", clientCaCert, "-out", clientP12, "-passout", "pass:").call()

  // Generate client cert with multiple SAN types for altNames parsing tests
  val multiSanClientKey = tmpDir / "multi-san-client-key.pem"
  val multiSanClientCert = tmpDir / "multi-san-client-cert.pem"

  os.proc("openssl", "genpkey", "-algorithm", "EC", "-pkeyopt", "ec_paramgen_curve:prime256v1", "-out", multiSanClientKey).call()
  os.proc("openssl", "req", "-new", "-key", multiSanClientKey, "-subj", "/CN=Multi SAN Client",
    "-addext", "subjectAltName=DNS:example.com,email:user@example.com,IP:127.0.0.1,URI:https://example.com",
    "-out", tmpDir / "multi-san-client-csr.pem").call()
  os.proc("openssl", "x509", "-req", "-in", tmpDir / "multi-san-client-csr.pem", "-CA", clientCaCert, "-CAkey", clientCaKey,
    "-copy_extensions", "copyall", "-days", "3650", "-out", multiSanClientCert).call()

  override def utestAfterAll(): Unit =
    os.remove.all(tmpDir)

  val tests = Tests:
    test("server"):
      withServer(serverKey, serverCert, None): url =>
        val response = requests.get(s"$url/hello", sslContext = clientContext(Some(serverKey -> serverCert), Some(serverCaCert)))
        assert(response.statusCode == 200)
        assert(response.text() == "Hello, world!")

    test("valid mtls"):
      withServer(serverKey, serverCert, Some(clientCaCert)): url =>
        val sslContext = clientContext(Some(clientKey -> clientCert), Some(serverCaCert))
        val response = requests.get(s"$url/hello", sslContext = sslContext)
        assert(response.statusCode == 200)
        assert(response.text() == "Hello, CN=Test Client!")

    test("client cert not configured"):
      // if client cert is not configured server side, it should be ignored
      withServer(serverKey, serverCert, None): url =>
        val sslContext = clientContext(Some(clientKey -> clientCert), Some(serverCaCert))
        val response = requests.get(s"$url/hello", sslContext = sslContext)
        assert(response.statusCode == 200)
        assert(response.text() == "Hello, world!")

    test("altnames"):
      withServer(serverKey, serverCert, Some(clientCaCert)): url =>
        val sslContext = clientContext(Some(multiSanClientKey -> multiSanClientCert), Some(serverCaCert))
        val response = requests.get(s"$url/altnames", sslContext = sslContext)
        assert(response.statusCode == 200)
        val altNames = response.text().split(",").toSet
        assert(altNames.contains("DNS:example.com"))
        assert(altNames.contains("Email:user@example.com"))
        assert(altNames.contains("IP:127.0.0.1"))
        assert(altNames.contains("URI:https://example.com"))

    test("invalid mtls"):
      withServer(serverKey, serverCert, Some(clientCaCert)): url =>
        val sslContext = clientContext(Some(clientKey -> clientCert), None)
        assertThrows[requests.InvalidCertException]:
          requests.get(s"$url/hello", sslContext = sslContext)
