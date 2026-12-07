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
    for (name, value) <- fields do
      require(Syntax.isToken(name), s"invalid header name: '$name'")
      require(Syntax.isFieldValue(value), s"invalid value for header '$name'")
      b.add(Syntax.toLowerAscii(name), value)
    b.result()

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
