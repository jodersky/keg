package keg.httpd
package http1

import java.io.EOFException
import java.nio.charset.StandardCharsets.ISO_8859_1
import keg.httpd.io.BufferedInput
import Syntax.*

/** How the length of a request body is determined (RFC 9112 §6.3). */
private[httpd] enum Framing:
  /** Exactly this many bytes follow. 0 if the request has no body. */
  case Length(length: Long)
  case Chunked

/** A parsed and validated request line and header section. */
private[httpd] final case class RequestHead(
  method: String,
  target: String,
  version: String,
  headers: Headers,
  framing: Framing,
  /** Whether the client allows the connection to be reused. */
  keepAlive: Boolean,
  /** Whether the client sent `Expect: 100-continue`. */
  expectContinue: Boolean,
  /** The requested protocol upgrade (HTTP/1.1 only), or null. */
  upgrade: String | Null = null
):
  /** Whether this is the start of HTTP/2's connection preface, which
    * continues with `SM\r\n\r\n` (RFC 9113 §3.4).
    */
  def isHttp2Preface: Boolean = version == "HTTP/2.0"

/** The request is invalid and must be answered with `status`, after which
  * the connection is closed.
  */
private[httpd] final class RequestHeadException(val status: Int, message: String)
    extends java.io.IOException(message)

/** Parser for HTTP/1.x request heads (request line and header section) and
  * trailer sections.
  *
  * The parser is strict wherever leniency could lead to request smuggling or
  * ambiguity:
  *   - lines must end in CRLF; bare CR and bare LF are rejected,
  *   - no whitespace is allowed between a field name and its colon,
  *   - obsolete line folding is rejected,
  *   - control characters in values are rejected,
  *   - conflicting or duplicate framing headers are rejected.
  *
  * Errors are reported with a [[RequestHeadException]] carrying the status to
  * reply with. A connection closed in the middle of a head results in an
  * [[java.io.EOFException]].
  *
  * One instance per connection; not thread-safe.
  */
private[httpd] final class HeadParser(
  maxRequestLineSize: Int,
  maxHeaderSize: Int,
  maxHeaderCount: Int
):

  // reusable scratch space for the token being parsed
  private var scratch = new Array[Byte](256)
  private var len = 0

  // remaining bytes allowed in the current section, and the status to send
  // when they're exceeded
  private var budget = 0
  private var budgetStatus = 0

  private inline def append(b: Int): Unit =
    if len == scratch.length then
      scratch = java.util.Arrays.copyOf(scratch, len * 2)
    scratch(len) = b.toByte
    len += 1

  private def next(in: BufferedInput): Int =
    budget -= 1
    if budget < 0 then
      throw new RequestHeadException(
        budgetStatus,
        if budgetStatus == 414 then "request line too long"
        else "header section too large"
      )
    in.read()

  private def bad(message: String) = new RequestHeadException(400, message)
  private def eof() = new EOFException("connection closed in the middle of a request")

  /** Parse a request head.
    *
    * The start of HTTP/2's connection preface, `PRI * HTTP/2.0` and an empty
    * header section, is returned as a head with version `HTTP/2.0`, see
    * [[RequestHead.isHttp2Preface]]. Other versions than 1.x get 505.
    *
    * @return null if the connection was closed before a request started
    */
  def parseRequest(in: BufferedInput): RequestHead =
    var b = in.read()

    // RFC 9112 §2.2: ignore empty lines before the request line
    var emptyLines = 0
    while b == CR do
      if in.read() != LF then throw bad("CR not followed by LF")
      emptyLines += 1
      if emptyLines > 4 then throw bad("too many empty lines before request")
      b = in.read()
    if b == -1 then return null

    budget = maxRequestLineSize - 1 // b was read
    budgetStatus = 414

    // method
    len = 0
    while b != SP do
      if b == -1 then throw eof()
      if !isTchar(b) then throw bad("invalid character in method")
      append(b)
      b = next(in)
    if len == 0 then throw bad("empty method")
    val method = intern(Constants.methods)

    // request target
    len = 0
    b = next(in)
    while b != SP do
      if b == -1 then throw eof()
      if !isTargetByte(b) then throw bad("invalid character in request target")
      append(b)
      b = next(in)
    if len == 0 then throw bad("empty request target")
    val target = new String(scratch, 0, len, ISO_8859_1)

    // version
    len = 0
    b = next(in)
    while b != CR do
      if b == -1 then throw eof()
      if b == LF then throw bad("bare LF in request line")
      if len == 8 then throw bad("invalid HTTP version")
      append(b)
      b = next(in)
    b = next(in)
    if b == -1 then throw eof()
    if b != LF then throw bad("CR not followed by LF")
    if method == "PRI" && target == "*" && len == 8 &&
      new String(scratch, 0, 8, ISO_8859_1) == "HTTP/2.0"
    then
      // the start of HTTP/2's connection preface
      val headers = parseFields(in)
      if !headers.isEmpty then throw new RequestHeadException(505, "unsupported HTTP version")
      return RequestHead(method, target, "HTTP/2.0", headers, Framing.Length(0), false, false)
    val version = parseVersion()

    val headers = parseFields(in)
    validate(method, target, version, headers)

  /** Parse a header or trailer section, up to and including the empty line
    * that ends it.
    */
  def parseFields(in: BufferedInput): Headers =
    budget = maxHeaderSize
    budgetStatus = 431
    val builder = new Headers.Builder
    var count = 0

    while true do
      var b = next(in)
      if b == -1 then throw eof()
      if b == CR then
        b = next(in)
        if b == -1 then throw eof()
        if b != LF then throw bad("CR not followed by LF")
        return builder.result()
      if b == LF then throw bad("bare LF in header section")
      if b == SP || b == HT then throw bad("obsolete line folding or leading whitespace")

      count += 1
      if count > maxHeaderCount then throw new RequestHeadException(431, "too many header fields")

      // name
      len = 0
      while b != ':' do
        if b == -1 then throw eof()
        if !isTchar(b) then throw bad("invalid character in header name")
        append(toLowerAscii(b))
        b = next(in)
      if len == 0 then throw bad("empty header name")
      val name = intern(Constants.headerNames)

      // value, without leading and trailing whitespace
      b = next(in)
      while b == SP || b == HT do b = next(in)
      len = 0
      while b != CR do
        if b == -1 then throw eof()
        if b == LF then throw bad("bare LF in header section")
        if !isFieldValueByte(b) then throw bad("invalid character in header value")
        append(b)
        b = next(in)
      b = next(in)
      if b == -1 then throw eof()
      if b != LF then throw bad("CR not followed by LF")
      while len > 0 && (scratch(len - 1) == SP || scratch(len - 1) == HT) do len -= 1
      builder.add(name, new String(scratch, 0, len, ISO_8859_1))

    throw new AssertionError("unreachable")

  private def parseVersion(): String =
    def at(i: Int) = scratch(i).toInt
    val wellFormed =
      len == 8 && at(0) == 'H' && at(1) == 'T' && at(2) == 'T' && at(3) == 'P' &&
        at(4) == '/' && Character.isDigit(at(5)) && at(6) == '.' && Character.isDigit(at(7))
    if !wellFormed then throw bad("invalid HTTP version")
    if at(5) != '1' then throw new RequestHeadException(505, "unsupported HTTP version")
    // RFC 9110 §6.2: a higher minor version is treated as the highest we support
    if at(7) == '0' then "HTTP/1.0" else "HTTP/1.1"

  /** The string in scratch, reusing a constant if there is one. */
  private def intern(table: Array[Array[String]]): String =
    if len < table.length then
      val candidates = table(len)
      var i = 0
      while i < candidates.length do
        val c = candidates(i)
        var j = 0
        while j < len && c.charAt(j) == scratch(j) do j += 1
        if j == len then return c
        i += 1
    new String(scratch, 0, len, ISO_8859_1)

  /** Check the header fields that affect the protocol, and determine framing,
    * persistence and expectations.
    */
  private def validate(
    method: String,
    target: String,
    version: String,
    headers: Headers
  ): RequestHead =
    val http11 = version == "HTTP/1.1"

    var contentLength = -1L
    var contentLengthCount = 0
    var codings = List.empty[String] // transfer codings, in reverse order
    var hasTransferEncoding = false
    var close = false
    var keepAlive = false
    var hostCount = 0
    var expectContinue = false
    var connectionUpgrade = false
    var upgrade: String | Null = null

    var i = 0
    while i < headers.size do
      val value = headers.values(i)
      headers.names(i) match
        case "content-length" =>
          contentLengthCount += 1
          contentLength = parseContentLength(value)
        case "transfer-encoding" =>
          hasTransferEncoding = true
          foreachListElement(value)(c => codings = c :: codings)
        case "connection" =>
          foreachListElement(value): option =>
            if option.equalsIgnoreCase("close") then close = true
            else if option.equalsIgnoreCase("keep-alive") then keepAlive = true
            else if option.equalsIgnoreCase("upgrade") then connectionUpgrade = true
        case "upgrade" =>
          // a list: several lines are the same as one, joined with commas
          upgrade = if upgrade == null then value else s"$upgrade, $value"
        case "host" =>
          hostCount += 1
        case "expect" if http11 =>
          // RFC 9110 §10.1.1: expectations in HTTP/1.0 requests are ignored
          if value.equalsIgnoreCase("100-continue") then expectContinue = true
          else throw new RequestHeadException(417, "unsupported expectation")
        case _ =>
      i += 1

    if hostCount > 1 || (http11 && hostCount == 0) then
      throw bad("a request must have exactly one host header")

    if contentLengthCount > 1 then throw bad("multiple content-length headers")

    val framing =
      if hasTransferEncoding then
        if contentLengthCount > 0 then throw bad("both content-length and transfer-encoding")
        if !http11 then throw bad("transfer-encoding in an HTTP/1.0 request")
        codings match
          case last :: earlier if last.equalsIgnoreCase("chunked") =>
            if earlier.exists(_.equalsIgnoreCase("chunked")) then
              throw bad("chunked applied more than once")
            if earlier.nonEmpty then
              throw new RequestHeadException(501, "unsupported transfer coding")
            Framing.Chunked
          case _ =>
            // the body length can't be determined (RFC 9112 §6.3)
            throw bad("chunked must be the final transfer coding")
      else Framing.Length(math.max(contentLength, 0))

    RequestHead(
      method,
      target,
      version,
      headers,
      framing,
      keepAlive = if http11 then !close else keepAlive && !close,
      expectContinue,
      // RFC 9110 §7.8: ignored in HTTP/1.0, and without `connection: upgrade`
      upgrade = if http11 && connectionUpgrade && upgrade != null && upgrade.nonEmpty then upgrade else null
    )

  private def parseContentLength(value: String): Long =
    // 18 digits always fit in a Long
    if value.isEmpty || value.length > 18 then throw bad("invalid content-length")
    var n = 0L
    var i = 0
    while i < value.length do
      val c = value.charAt(i)
      if c < '0' || c > '9' then throw bad("invalid content-length")
      n = n * 10 + (c - '0')
      i += 1
    n

private object Constants:

  /** Strings indexed by length, for interning. */
  private def byLength(strings: String*): Array[Array[String]] =
    val max = strings.map(_.length).max
    Array.tabulate(max + 1)(n => strings.filter(_.length == n).toArray)

  val methods = byLength(
    "GET", "HEAD", "POST", "PUT", "DELETE", "CONNECT", "OPTIONS", "TRACE", "PATCH"
  )

  val headerNames = byLength(
    "accept",
    "accept-encoding",
    "accept-language",
    "authorization",
    "cache-control",
    "connection",
    "content-length",
    "content-type",
    "cookie",
    "expect",
    "host",
    "if-modified-since",
    "if-none-match",
    "origin",
    "referer",
    "sec-websocket-key",
    "sec-websocket-version",
    "transfer-encoding",
    "upgrade",
    "user-agent",
    "x-forwarded-for",
    "x-forwarded-proto",
    "x-request-id"
  )
