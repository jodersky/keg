package keg.httpd

/** HTTP header (or trailer) fields.
  *
  * Names are lowercased. Lookups ignore case. A field that appears several
  * times keeps its separate values, in the order received.
  */
final class Headers private[httpd] (
  private[httpd] val names: Array[String],
  private[httpd] val values: Array[String],
  val size: Int
):

  def isEmpty: Boolean = size == 0

  /** The first value of a field. */
  def get(name: String): Option[String] =
    var i = 0
    while i < size do
      if Syntax.nameEquals(names(i), name) then return Some(values(i))
      i += 1
    None

  /** The first value of a field, or `default`. */
  def getOrElse(name: String, default: => String): String = get(name).getOrElse(default)

  /** Whether the field is present. */
  def contains(name: String): Boolean = get(name).isDefined

  /** All values of a field. */
  def getAll(name: String): Seq[String] =
    val b = Seq.newBuilder[String]
    var i = 0
    while i < size do
      if Syntax.nameEquals(names(i), name) then b += values(i)
      i += 1
    b.result()

  /** All fields, in the order received. */
  def foreach(f: (String, String) => Unit): Unit =
    var i = 0
    while i < size do
      f(names(i), values(i))
      i += 1

  /** All fields, in the order received. */
  def iterator: Iterator[(String, String)] =
    Iterator.range(0, size).map(i => names(i) -> values(i))

  /** These fields followed by `field`, another value if the field is present
    * already.
    *
    * @throws IllegalArgumentException as [[Headers.of]]
    */
  def +(field: (String, String)): Headers =
    val b = new Headers.Builder
    foreach(b.add)
    Headers.addChecked(b, field._1, field._2)
    b.result()

  /** These fields with `name` set to `value` only: its first value is
    * replaced, the others removed. Appended if the field is absent.
    *
    * @throws IllegalArgumentException as [[Headers.of]]
    */
  def updated(name: String, value: String): Headers =
    val b = new Headers.Builder
    var replaced = false
    foreach: (n, v) =>
      if !Syntax.nameEquals(n, name) then b.add(n, v)
      else if !replaced then
        Headers.addChecked(b, name, value)
        replaced = true
    if !replaced then Headers.addChecked(b, name, value)
    b.result()

  /** These fields without `name`. */
  def removed(name: String): Headers = filter((n, _) => !Syntax.nameEquals(n, name))

  /** The fields for which `f` holds, in order. */
  def filter(f: (String, String) => Boolean): Headers =
    val b = new Headers.Builder
    foreach((n, v) => if f(n, v) then b.add(n, v))
    b.result()

  /** Each field replaced by the one `f` returns, in order.
    *
    * @throws IllegalArgumentException as [[Headers.of]]
    */
  def map(f: (String, String) => (String, String)): Headers =
    val b = new Headers.Builder
    foreach: (n, v) =>
      val (n1, v1) = f(n, v)
      Headers.addChecked(b, n1, v1)
    b.result()

  /** Each field replaced by the fields `f` returns, in order.
    *
    * @throws IllegalArgumentException as [[Headers.of]]
    */
  def flatMap(f: (String, String) => IterableOnce[(String, String)]): Headers =
    val b = new Headers.Builder
    foreach((n, v) => f(n, v).iterator.foreach((n1, v1) => Headers.addChecked(b, n1, v1)))
    b.result()

  override def equals(other: Any): Boolean = other match
    case h: Headers =>
      size == h.size && (0 until size).forall(i =>
        names(i) == h.names(i) && values(i) == h.values(i)
      )
    case _ => false

  override def hashCode(): Int =
    var h = size
    var i = 0
    while i < size do
      h = 31 * h + names(i).hashCode
      h = 31 * h + values(i).hashCode
      i += 1
    h

  override def toString: String =
    val b = new StringBuilder("Headers(")
    var i = 0
    while i < size do
      if i > 0 then b ++= ", "
      b ++= names(i) ++= ": " ++= values(i)
      i += 1
    b += ')'
    b.result()

object Headers:

  val empty: Headers = new Headers(Array.empty, Array.empty, 0)

  /** Create headers from name-value pairs, in order. Names are lowercased.
    *
    * @throws IllegalArgumentException if a name is not a valid token, or a
    *   value contains characters that are not allowed (CR, LF, NUL, other
    *   controls, or characters outside ISO-8859-1)
    */
  def of(fields: (String, String)*): Headers =
    val b = new Builder
    for (name, value) <- fields do addChecked(b, name, value)
    b.result()

  /** Add a field to `b`, checked and with its name lowercased, as in [[of]]. */
  private def addChecked(b: Builder, name: String, value: String): Unit =
    require(Syntax.isToken(name), s"invalid header name: '$name'")
    require(Syntax.isFieldValue(value), s"invalid value for header '$name'")
    b.add(Syntax.toLowerAscii(name), value)

  /** Unchecked builder; callers are responsible for valid, lowercase names. */
  private[httpd] final class Builder:
    private var names = new Array[String](16)
    private var values = new Array[String](16)
    private var size = 0

    def add(name: String, value: String): Unit =
      if size == names.length then
        names = java.util.Arrays.copyOf(names, size * 2)
        values = java.util.Arrays.copyOf(values, size * 2)
      names(size) = name
      values(size) = value
      size += 1

    def result(): Headers =
      if size == 0 then empty else new Headers(names, values, size)
