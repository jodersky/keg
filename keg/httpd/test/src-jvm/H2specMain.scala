package keg.httpd

/** A server for h2spec (https://github.com/summerwind/h2spec), the HTTP/2
  * conformance tests, with the test certificates:
  * {{{
  * ./mill keg.httpd.jvm.test.runMain keg.httpd.H2specMain 8080 8443
  * h2spec -p 8080        # prior knowledge
  * h2spec -p 8443 -t -k # TLS with ALPN
  * }}}
  */
object H2specMain:
  def main(args: Array[String]): Unit =
    val Array(port, tlsPort) = args.map(_.toInt)
    val handler: (Request, Response) => Unit = (req, res) =>
      req.body().readAllBytes()
      val out = res.body()
      out.write("hello".getBytes)
      out.close()
    HttpServer(
      handler,
      Seq(
        Listener.Tcp("127.0.0.1", port),
        Listener.Tcp("127.0.0.1", tlsPort, tls = Some(Tls.Context(TlsTest.serverContext)))
      )
    ).start()
