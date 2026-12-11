package keg.util

/** Named values, where a name can have several values: query parameters or
  * form fields.
  *
  * Names are compared exactly: unlike HTTP header names, query parameter and
  * form field names are case-sensitive. The fields keep their order, also
  * across names. Access by name returns the first value of a name; all its
  * values are returned by `getAll`.
  *
  * Lookups are linear in the number of fields, which suits the small number
  * of fields of queries and forms.
  *
  * @tparam V the type of values
  */
final class MultiDict[V] private (val items: Vector[(String, V)]):

  /** The first value of `name`. */
  def get(name: String): Option[V] =
    items.collectFirst { case (n, v) if n == name => v }

  /** The first value of `name`, or `default`. */
  def getOrElse(name: String, default: => V): V = get(name).getOrElse(default)

  /** All values of `name`, in order. */
  def getAll(name: String): Seq[V] = items.collect { case (n, v) if n == name => v }

  def contains(name: String): Boolean = items.exists(_._1 == name)

  /** The first value of `name`.
    *
    * @throws NoSuchElementException if there is none
    */
  def apply(name: String): V =
    get(name).getOrElse(throw new NoSuchElementException(s"key not found: $name"))

  /** These fields followed by `field`. */
  def +(field: (String, V)): MultiDict[V] = MultiDict.of(items :+ field)

  def map[W](fn: (String, V) => (String, W)): MultiDict[W] =
    MultiDict.of(items.map(fn.tupled))

  def flatMap[W](fn: (String, V) => IterableOnce[(String, W)]): MultiDict[W] =
    MultiDict.of(items.flatMap(fn.tupled))

  def mapValues[W](fn: V => W): MultiDict[W] =
    MultiDict.of(items.map((n, v) => n -> fn(v)))

  def mapKeys(fn: String => String): MultiDict[V] =
    MultiDict.of(items.map((n, v) => fn(n) -> v))

  def filterKeys(fn: String => Boolean): MultiDict[V] =
    MultiDict.of(items.filter((n, _) => fn(n)))

  def filterValues(fn: V => Boolean): MultiDict[V] =
    MultiDict.of(items.filter((_, v) => fn(v)))

  def filter(fn: (String, V) => Boolean): MultiDict[V] =
    MultiDict.of(items.filter(fn.tupled))

  /** The names, each once, in the order of their first value. */
  def keys: Seq[String] = items.map(_._1).distinct

  /** All values, in order. */
  def values: Seq[V] = items.map(_._2)

  def isEmpty: Boolean = items.isEmpty
  def nonEmpty: Boolean = items.nonEmpty

  override def equals(other: Any): Boolean = other match
    case md: MultiDict[?] => items == md.items
    case _ => false

  override def hashCode(): Int = items.hashCode()

  override def toString: String =
    items.map((n, v) => s"$n -> $v").mkString("MultiDict(", ", ", ")")

object MultiDict:
  def empty[V]: MultiDict[V] = of(Vector.empty)

  /** The fields, in order. */
  def apply[V](fields: (String, V)*): MultiDict[V] = of(fields.toVector)

  /** The fields, in order. */
  def fromPairs[V](fields: IterableOnce[(String, V)]): MultiDict[V] =
    of(Vector.from(fields))

  private def of[V](items: Vector[(String, V)]): MultiDict[V] = new MultiDict(items)
