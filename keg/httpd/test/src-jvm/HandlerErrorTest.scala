package keg.httpd

import keg.httpd.ServerTest.{Client, port, withServer}
import utest.*

/** Handler failures that only the JVM reports as exceptions. */
object HandlerErrorTest extends TestSuite:

  private def recurse(n: Int): Int = recurse(n + 1) + 1 // not a tail call

  val tests = Tests:
    test("stack overflow is answered like an exception"):
      withServer((_, _) => recurse(0)): server =>
        val c = Client(server.port)
        c.send("GET / HTTP/1.1\r\nhost: x\r\n\r\n")
        assert(c.readResponse()._1 == "HTTP/1.1 500 Internal Server Error")
        assert(c.closed)
