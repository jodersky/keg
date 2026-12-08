package keg.transport

import java.nio.file.Path

object Platform:

  def mkSslSocket(
    key: Path,
    cert: Path,
    clientCa: Option[Path] = None
  ): java.net.ServerSocket =
    throw new UnsupportedOperationException("SSL sockets are not supported on this platform")

  def extractClientCertificate(socket: java.net.Socket): Option[keg.model.ClientCertificate] = None

  def defaultTransport: Transport = httpd.HttpdTransport

  /** Start a thread for the httpd transport. A platform thread: on Scala
    * Native, a virtual thread blocked in a system call (e.g. a socket write)
    * holds on to its carrier, and carriers are limited.
    */
  def startThread(name: String)(body: => Unit): Thread =
    Thread.ofPlatform().name(name).daemon(true).start(() => body)

  /** Scala Native has no TLS implementation (`javax.net.ssl`). */
  def httpdTls(key: Path, cert: Path, clientCa: Option[Path]): keg.httpd.Tls =
    throw new UnsupportedOperationException("HTTPS is not supported on this platform")

  def httpdClientCertificate(req: keg.httpd.Request): Option[keg.model.ClientCertificate] = None
