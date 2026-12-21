package keg.main

import java.nio.file.Path

object Platform:

  def mkSslContext(
    key: Path,
    cert: Path,
    clientCa: Option[Path] = None
  ): javax.net.ssl.SSLContext =
    Ssl.mkSslContext(key, cert, clientCa)

  /** Start a thread for the httpd transport: virtual on the JVM. */
  def startThread(name: String)(body: => Unit): Thread =
    Thread.ofVirtual().name(name).start(() => body)

  /** TLS settings for an httpd listener. */
  def httpdTls(key: Path, cert: Path, clientCa: Option[Path]): keg.httpd.Tls =
    keg.httpd.Tls.Context(
      Ssl.mkSslContext(key, cert, clientCa),
      // the application decides what a missing certificate means
      if clientCa.isDefined then keg.httpd.ClientAuth.Requested else keg.httpd.ClientAuth.Off
    )

  def httpdClientCertificate(req: keg.httpd.Request): Option[keg.model.ClientCertificate] =
    req.tlsSession().flatMap(Ssl.extractClientCert)

  /** Open a classpath resource, or null if there is no such resource or it is
    * a directory (whose stream would be a listing of its entries).
    */
  def openResource(path: String): keg.model.Static.Opened | Null =
    val url = getClass.getResource(path)
    if url == null then null
    else url.openConnection() match
      case jar: java.net.JarURLConnection =>
        val entry = jar.getJarEntry
        if entry == null || entry.isDirectory then null
        else
          val length = entry.getSize
          keg.model.Static.Opened(jar.getInputStream, if length >= 0 then Some(length) else None)
      case _ if url.getProtocol == "file" =>
        keg.model.Static.openFile(java.nio.file.Paths.get(url.toURI))
      case other =>
        val length = other.getContentLengthLong
        keg.model.Static.Opened(other.getInputStream, if length >= 0 then Some(length) else None)
