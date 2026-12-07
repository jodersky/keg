import utest.*
import keg.model.Cookie

object CookieTest extends TestSuite:
  val tests = Tests:
    test("parse"):
      def pairs(headers: String*) = Cookie.fromHeaderValue(headers).map(c => c.name -> c.value)
      assert(pairs("a=1; b=2", "c=3") == Seq("a" -> "1", "b" -> "2", "c" -> "3"))
      assert(pairs(" a = 1 ;; =x; b") == Seq("a" -> "1", "b" -> ""))
      assert(pairs("a=\"quoted value\"", "b=\"") == Seq("a" -> "quoted value", "b" -> "\""))
      assert(pairs("a=x=y") == Seq("a" -> "x=y"))
      assert(pairs() == Seq())

    test("format"):
      assert(Cookie.toHeaderValue(Cookie("a", "b")) == "a=b; SameSite=Lax")
      val c = Cookie(
        "a", "b",
        path = "/p",
        domain = "x.com",
        maxAge = 10,
        expires = java.time.Instant.parse("1994-11-06T08:49:37Z"),
        secure = true,
        httpOnly = true,
        sameSite = "Strict"
      )
      assert(Cookie.toHeaderValue(c) ==
        "a=b; Path=/p; Domain=x.com; Max-Age=10; Expires=Sun, 06 Nov 1994 08:49:37 GMT; Secure; HttpOnly; SameSite=Strict")
