package keg.httpd

/** Character classes and helpers from RFC 9110 and RFC 9112.
  *
  * Bytes are passed as Ints in 0..255 (callers check for EOF first).
  */
private[httpd] object Syntax:
  final val CR = 13
  final val LF = 10
  final val SP = 32
  final val HT = 9

  private val tchars: Array[Boolean] =
    val a = new Array[Boolean](256)
    for c <- "!#$%&'*+-.^_`|~0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ" do
      a(c) = true
    a

  /** A character allowed in a token (header names, methods). */
  def isTchar(b: Int): Boolean = tchars(b)

  /** A byte allowed in a field value: visible ASCII, SP, HTAB, or obs-text.
    * Excludes CR, LF, NUL, other controls and DEL.
    */
  def isFieldValueByte(b: Int): Boolean =
    b == HT || (b >= 0x20 && b != 0x7f)

  /** A byte allowed in a request target: visible ASCII. */
  def isTargetByte(b: Int): Boolean = b >= 0x21 && b <= 0x7e

  def isToken(s: String): Boolean =
    if s.isEmpty then return false
    var i = 0
    while i < s.length do
      val c = s.charAt(i)
      if c > 0xff || !tchars(c) then return false
      i += 1
    true

  /** Whether a string can be sent as a field value. Characters must fit in
    * ISO-8859-1, as values are sent byte for byte.
    */
  def isFieldValue(s: String): Boolean =
    var i = 0
    while i < s.length do
      val c = s.charAt(i)
      if c > 0xff || !isFieldValueByte(c) then return false
      i += 1
    true

  def toLowerAscii(c: Int): Int =
    if c >= 'A' && c <= 'Z' then c + 32 else c

  /** Lowercase ASCII letters only (locale-independent). Returns the same
    * instance if there is nothing to change.
    */
  def toLowerAscii(s: String): String =
    var i = 0
    while i < s.length && !(s.charAt(i) >= 'A' && s.charAt(i) <= 'Z') do i += 1
    if i == s.length then s
    else
      val chars = s.toCharArray
      while i < chars.length do
        chars(i) = toLowerAscii(chars(i)).toChar
        i += 1
      new String(chars)

  /** Compare a lowercase name with another name, ignoring ASCII case. */
  def nameEquals(lower: String, other: String): Boolean =
    if lower.length != other.length then return false
    var i = 0
    while i < lower.length do
      if lower.charAt(i) != toLowerAscii(other.charAt(i)) then return false
      i += 1
    true

  /** Call `f` on each element of a comma-separated list value (RFC 9110
    * §5.6.1), with surrounding whitespace trimmed and empty elements skipped.
    */
  inline def foreachListElement(value: String)(inline f: String => Unit): Unit =
    var start = 0
    while start <= value.length do
      var end = value.indexOf(',', start)
      if end < 0 then end = value.length
      var a = start
      var b = end
      while a < b && (value.charAt(a) == ' ' || value.charAt(a) == '\t') do a += 1
      while b > a && (value.charAt(b - 1) == ' ' || value.charAt(b - 1) == '\t') do b -= 1
      if a < b then f(value.substring(a, b))
      start = end + 1
