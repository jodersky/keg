package keg.transport

import java.nio.file.Path

object Platform:

  def mkSslContext(
    key: Path,
    cert: Path,
    clientCa: Option[Path] = None
  ): javax.net.ssl.SSLContext =
    Ssl.mkSslContext(key, cert, clientCa)

  def defaultTransport: Transport = httpd.HttpdTransport

  /** Start a thread for the httpd transport: virtual on the JVM. */
  def startThread(name: String)(body: => Unit): Thread =
    Thread.ofVirtual().name(name).start(() => body)

  /** TLS settings for an httpd listener. */
  def httpdTls(key: Path, cert: Path, clientCa: Option[Path]): keg.httpd.Tls =
    keg.httpd.Tls(
      Ssl.mkSslContext(key, cert, clientCa),
      // the application decides what a missing certificate means
      if clientCa.isDefined then keg.httpd.ClientAuth.Requested else keg.httpd.ClientAuth.Off
    )

  def httpdClientCertificate(req: keg.httpd.Request): Option[keg.model.ClientCertificate] =
    req.tlsSession().flatMap(Ssl.extractClientCert)
