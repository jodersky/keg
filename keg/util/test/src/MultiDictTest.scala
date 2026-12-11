import keg.util.MultiDict
import utest.*

object MultiDictTest extends TestSuite:

  val md = MultiDict("a" -> 1, "b" -> 2, "a" -> 3, "a" -> 4)

  val tests = Tests:

    test("get returns the first value"):
      assert(md.get("a") == Some(1))
      assert(md.get("b") == Some(2))
      assert(md.get("c") == None)
      assert(md.getOrElse("c", 0) == 0)

    test("getAll returns all values, in order"):
      assert(md.getAll("a") == Seq(1, 3, 4))
      assert(md.getAll("c") == Seq.empty)

    test("names are case-sensitive"):
      assert(MultiDict("a" -> 1).get("A") == None)

    test("apply returns the first value or throws"):
      assert(md("a") == 1)
      assertThrows[NoSuchElementException](md("c"))

    test("fields keep their order, also across names"):
      assert(md.items == Seq("a" -> 1, "b" -> 2, "a" -> 3, "a" -> 4))
      assert(md.keys == Seq("a", "b"))
      assert(md.values == Seq(1, 2, 3, 4))
      assert(MultiDict.fromPairs(md.items) == md)

    test("+ appends a field"):
      assert((md + ("b" -> 5)).getAll("b") == Seq(2, 5))

    test("map and flatMap transform fields, in order"):
      assert(md.map((k, v) => (k, v.toString)).items == Seq("a" -> "1", "b" -> "2", "a" -> "3", "a" -> "4"))
      assert(MultiDict("a" -> 1, "b" -> 2).flatMap((k, v) => Seq(k -> v, k -> v * 10)).items ==
        Seq("a" -> 1, "a" -> 10, "b" -> 2, "b" -> 20))

    test("mapValues and mapKeys"):
      assert(md.mapValues(_ * 2).getAll("a") == Seq(2, 6, 8))
      assert(MultiDict("a" -> 1, "A" -> 2).mapKeys(_.toLowerCase).getAll("a") == Seq(1, 2))

    test("filters"):
      assert(md.filterKeys(_ == "b").items == Seq("b" -> 2))
      assert(md.filterValues(_ > 2).items == Seq("a" -> 3, "a" -> 4))
      assert(md.filter((k, v) => k == "a" && v > 1).items == Seq("a" -> 3, "a" -> 4))
      assert(!md.filterValues(_ > 2).contains("b"))

    test("empty"):
      val empty = MultiDict.empty[Int]
      assert(empty.isEmpty)
      assert(empty.get("a") == None)
      assert(empty.keys.isEmpty)
      assert(md.nonEmpty)
