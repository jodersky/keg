package keg.httpd

import keg.httpd.ServerTest.Client
import utest.*
import java.io.{BufferedReader, InputStreamReader}
import java.util.concurrent.{LinkedBlockingQueue, TimeUnit}

/** The pattern of [[ShutdownMain]], in a separate JVM. */
object ProcessTest extends TestSuite:

  val tests = Tests:
    test("main returns, the server runs until SIGTERM, then stops gracefully"):
      val javaBin = java.nio.file.Path.of(System.getProperty("java.home"), "bin", "java").toString
      val proc = ProcessBuilder(javaBin, "-cp", System.getProperty("java.class.path"), "keg.httpd.ShutdownMain")
        .redirectErrorStream(true)
        .start()
      try
        // read the output as it comes: the pipe may be gone once it exits
        val lines = LinkedBlockingQueue[String]()
        Thread.ofVirtual().start: () =>
          val out = BufferedReader(InputStreamReader(proc.getInputStream))
          var line = out.readLine()
          while line != null do
            lines.put(line)
            line = out.readLine()
        def nextLine() = lines.poll(10, TimeUnit.SECONDS)
        val port = nextLine().toInt
        Thread.sleep(500) // main has returned
        assert(proc.isAlive)

        val c = Client(port)
        c.send("GET /fast HTTP/1.1\r\nhost: x\r\n\r\n")
        assert(c.readResponse()._3 == "/fast")

        // a request in progress when SIGTERM arrives completes
        val slow = Client(port)
        slow.send("GET /slow HTTP/1.1\r\nhost: x\r\n\r\n")
        Thread.sleep(200)
        proc.toHandle.destroy() // SIGTERM (Process.destroy also closes the output)
        assert(slow.readResponse()._3 == "/slow")
        assert(proc.waitFor(10, TimeUnit.SECONDS))
        assert(proc.exitValue() == 143) // 128 + SIGTERM
        assert(nextLine() == "stopped")
      finally proc.destroyForcibly()
