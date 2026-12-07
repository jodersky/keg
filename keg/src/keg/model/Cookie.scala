package keg.model

case class Cookie(
    name: String,
    value: String,
    comment: String = null,
    domain: String = null,
    expires: java.time.Instant = null,
    maxAge: Integer = null,
    path: String = null,
    discard: Boolean = false,
    httpOnly: Boolean = false,
    secure: Boolean = false,
    sameSite: String = "Lax"
)

object Cookie:

  /** Parse the values of request `Cookie` headers (RFC 6265 §5.4).
    *
    * Each header is a list of `name=value` pairs separated by semicolons;
    * requests carry no attributes. Values enclosed in double quotes are
    * unquoted. Pairs without a name are skipped.
    */
  def fromHeaderValue(headerValues: Seq[String]): Seq[Cookie] =
    val result = Seq.newBuilder[Cookie]
    for header <- headerValues; pair <- header.split(';') do
      val eq = pair.indexOf('=')
      val name = (if eq < 0 then pair else pair.substring(0, eq)).trim
      val value =
        val v = if eq < 0 then "" else pair.substring(eq + 1).trim
        if v.length >= 2 && v.charAt(0) == '"' && v.charAt(v.length - 1) == '"' then
          v.substring(1, v.length - 1)
        else v
      if name.nonEmpty then result += Cookie(name, value)
    result.result()

  /** Format a cookie as the value of a `Set-Cookie` response header (RFC 6265
    * §4.1).
    *
    * The obsolete `comment` and `discard` attributes are not sent.
    */
  def toHeaderValue(cookie: Cookie): String =
    val sb = new StringBuilder
    sb.append(cookie.name).append('=').append(cookie.value)
    if cookie.path != null then sb.append("; Path=").append(cookie.path)
    if cookie.domain != null then sb.append("; Domain=").append(cookie.domain)
    if cookie.maxAge != null then sb.append("; Max-Age=").append(cookie.maxAge)
    if cookie.expires != null then sb.append("; Expires=").append(httpDate(cookie.expires))
    if cookie.secure then sb.append("; Secure")
    if cookie.httpOnly then sb.append("; HttpOnly")
    if cookie.sameSite != null then sb.append("; SameSite=").append(cookie.sameSite)
    sb.result()

  private val days = Array("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")
  private val months =
    Array("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")

  /** IMF-fixdate (RFC 9110 §5.6.7), e.g. "Sun, 06 Nov 1994 08:49:37 GMT". */
  private def httpDate(instant: java.time.Instant): String =
    val t = java.time.LocalDateTime.ofEpochSecond(instant.getEpochSecond, 0, java.time.ZoneOffset.UTC)
    def two(n: Int) = if n < 10 then "0" + n else n.toString
    days(t.getDayOfWeek.getValue - 1) + ", " + two(t.getDayOfMonth) + " " +
      months(t.getMonthValue - 1) + " " + t.getYear + " " +
      two(t.getHour) + ":" + two(t.getMinute) + ":" + two(t.getSecond) + " GMT"
