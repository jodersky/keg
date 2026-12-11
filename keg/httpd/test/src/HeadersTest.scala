package keg.httpd

import utest.*

object HeadersTest extends TestSuite:

  val h = Headers.of("Content-Type" -> "text/plain", "X-A" -> "1", "x-a" -> "2")

  def fields(headers: Headers): Seq[(String, String)] = headers.iterator.toSeq

  val tests = Tests:
    test("lookups ignore case"):
      assert(h.get("content-type") == Some("text/plain"))
      assert(h.get("CONTENT-TYPE") == Some("text/plain"))
      assert(h.getAll("X-a") == Seq("1", "2"))
      assert(h.contains("x-A"))
      assert(!h.contains("x-b"))
      assert(h.getOrElse("x-b", "none") == "none")

    test("+ adds a value, at the end"):
      assert(fields(h + ("X-B" -> "3")) == Seq("content-type" -> "text/plain", "x-a" -> "1", "x-a" -> "2", "x-b" -> "3"))
      assert((h + ("x-a" -> "3")).getAll("x-a") == Seq("1", "2", "3"))

    test("updated replaces all values, in place of the first"):
      assert(fields(h.updated("X-A", "3")) == Seq("content-type" -> "text/plain", "x-a" -> "3"))
      assert(fields(h.updated("x-b", "4")).last == "x-b" -> "4")

    test("removed"):
      assert(fields(h.removed("X-A")) == Seq("content-type" -> "text/plain"))
      assert(h.removed("x-b") == h)

    test("filter, map and flatMap keep the order"):
      assert(fields(h.filter((_, v) => v != "1")) == Seq("content-type" -> "text/plain", "x-a" -> "2"))
      assert(fields(h.map((n, v) => (n.toUpperCase, v + "!"))) ==
        Seq("content-type" -> "text/plain!", "x-a" -> "1!", "x-a" -> "2!"))
      assert(fields(h.flatMap((n, v) => if n == "x-a" then Seq(n -> v, "x-b" -> v) else Nil)) ==
        Seq("x-a" -> "1", "x-b" -> "1", "x-a" -> "2", "x-b" -> "2"))

    test("results are checked"):
      assertThrows[IllegalArgumentException](h + ("bad name" -> "v"))
      assertThrows[IllegalArgumentException](h.updated("x-a", "line\r\nbreak"))
      assertThrows[IllegalArgumentException](h.map((n, v) => (n, "\n")))
