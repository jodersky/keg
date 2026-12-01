import utest.*

object resolutionApp extends keg.Api

case class ResolutionPoint(x: Int, y: Int) derives upickle.default.ReadWriter

/** Checks which FromRequest instances keg.Api resolves to. This depends on
  * Scala's rules for choosing between givens, which changed in Scala 3.7. */
object FromRequestResolutionTest extends TestSuite:
  val tests = Tests:
    test("String and Array[Byte] read the raw body, not JSON"):
      assert(summon[resolutionApp.FromRequest[String]] eq resolutionApp.StringFromRequest)
      assert(summon[resolutionApp.FromRequest[Array[Byte]]] eq resolutionApp.ByteArrayFromRequest)

    test("the context is not read as JSON"):
      // Context is Unit in keg.Api, which has a JSON Reader too
      assert(summon[resolutionApp.FromRequest[resolutionApp.Context]] eq resolutionApp.ContextFromRequest)

    test("case classes are read as JSON"):
      val fr = summon[resolutionApp.FromRequest[ResolutionPoint]]
      assert(fr.isInstanceOf[resolutionApp.jsonFromRequest[?]])
