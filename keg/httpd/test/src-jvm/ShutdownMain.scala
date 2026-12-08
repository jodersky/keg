package keg.httpd

import scala.concurrent.duration.*

/** The recommended way to run a server (see [[HttpServer]]), for
  * [[ProcessTest]]: returns from `main` after starting it.
  */
object ShutdownMain:
  def main(args: Array[String]): Unit =
    val handler: (Request, Response) => Unit = (req, res) =>
      if req.target() == "/slow" then Thread.sleep(1000)
      val out = res.body()
      out.write(req.target().getBytes)
      out.close()
    val server = HttpServer(handler, Seq(Listener.Tcp("127.0.0.1", 0)))
    server.start()
    Runtime.getRuntime.addShutdownHook(Thread(() =>
      server.stop()
      server.awaitTermination()
      println("stopped")
    ))
    println(server.boundAddresses.head.asInstanceOf[java.net.InetSocketAddress].getPort)
