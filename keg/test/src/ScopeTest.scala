import utest.*

object ScopeTest extends TestSuite:

  val done = keg.Scope.Outcome.Completed(keg.Response[keg.Data]("ok"))

  val tests = Tests:

    test("actions run on close, the last deferred first"):
      val scope = keg.Scope()
      val ran = collection.mutable.ListBuffer.empty[String]
      scope.defer(ran += "a")
      scope.defer(ran += "b")
      assert(ran.isEmpty)
      scope.close(done)
      assert(ran.toList == List("b", "a"))

    test("onClose actions get the outcome, in the same order"):
      val scope = keg.Scope()
      val ran = collection.mutable.ListBuffer.empty[Any]
      scope.onClose(outcome => ran += outcome)
      scope.defer(ran += "deferred")
      scope.close(done)
      assert(ran.toList == List("deferred", done))

    test("a failing action doesn't stop the others"):
      val scope = keg.Scope()
      var ran = false
      scope.defer { ran = true }
      scope.defer(throw RuntimeException("boom"))
      scope.close(done)
      assert(ran)

    test("closing again does nothing"):
      val scope = keg.Scope()
      var count = 0
      scope.defer(count += 1)
      scope.close(done)
      scope.close(keg.Scope.Outcome.Failed(RuntimeException()))
      assert(count == 1)

    test("an action registered after close runs right away"):
      val scope = keg.Scope()
      scope.close(done)
      var ran = false
      scope.defer { ran = true }
      assert(ran)
      var seen: Any = null
      scope.onClose(outcome => seen = outcome)
      assert(seen == done)
