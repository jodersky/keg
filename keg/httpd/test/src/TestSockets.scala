package keg.httpd

import java.nio.file.Files

/** Sockets for tests, on both platforms. */
object TestSockets:

  /** Two connected sockets: (server side, client side). */
  def pair(): (Conn, Conn) =
    val dir = Files.createTempDirectory("httpd-test")
    val path = dir.resolve("p.sock")
    val acceptor = Platform.listenUnix(path, 1)
    try
      val client = Platform.connectUnix(path)
      (acceptor.accept(), client)
    finally
      acceptor.close()
      Files.deleteIfExists(path)
      Files.delete(dir)
