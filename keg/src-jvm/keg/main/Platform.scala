package keg.main

import scala.jdk.CollectionConverters.*

object Platform:

  /** Start a thread for the httpd transport: virtual on the JVM. */
  def startThread(name: String)(body: => Unit): Thread =
    Thread.ofVirtual().name(name).start(() => body)

  /** The certificate the client presented, if any. */
  def httpdClientCertificate(req: keg.httpd.Request): Option[keg.model.ClientCertificate] =
    req.tlsSession().flatMap(clientCertificate)

  private def clientCertificate(sslSession: javax.net.ssl.SSLSession): Option[keg.model.ClientCertificate] =
    try
      val certs = sslSession.getPeerCertificates()
      if certs == null || certs.isEmpty then None
      else
        val x509 = certs.head.asInstanceOf[java.security.cert.X509Certificate]
        val subjectName = x509.getSubjectX500Principal.getName()

        val altNames =
          val raw = x509.getSubjectAlternativeNames()
          if raw == null then Seq.empty
          else
            raw.asScala.toSeq.flatMap: entry =>
              val tpe = entry.get(0).asInstanceOf[Int]
              val value = entry.get(1).toString
              val altNameType = tpe match
                case 1 => Some(keg.model.ClientCertificate.AltNameType.Email)
                case 2 => Some(keg.model.ClientCertificate.AltNameType.DNS)
                case 6 => Some(keg.model.ClientCertificate.AltNameType.URI)
                case 7 => Some(keg.model.ClientCertificate.AltNameType.IP)
                case _ => Some(keg.model.ClientCertificate.AltNameType.Other)
              altNameType.map(_ -> value)
        Some(keg.model.ClientCertificate(subjectName, altNames))
    catch
      case _: javax.net.ssl.SSLPeerUnverifiedException => None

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
