package keg.forms

import java.io.InputStream
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.charset.StandardCharsets.US_ASCII
import java.io.ByteArrayOutputStream

// https://url.spec.whatwg.org/#concept-urlencoded
// https://html.spec.whatwg.org/multipage/form-control-infrastructure.html#multipart-form-data
// https://www.rfc-editor.org/rfc/rfc7578
// https://www.rfc-editor.org/rfc/rfc2046#section-5.1.1


object FormParser:

  sealed trait FormParseException extends Exception

  /** Exception thrown when the form data exceeds the maximum allowed size */
  class FormTooLargeException(val bytesRead: Long, val maxSize: Long)
      extends Exception(s"Form data exceeded maximum size: $bytesRead > $maxSize bytes") with FormParseException

  class InvalidFormEncodingException(message: String) extends Exception(message) with FormParseException

  /** Parses an `application/x-www-form-urlencoded` body, as specified by
    * https://url.spec.whatwg.org/#concept-urlencoded-parser, except that
    * malformed percent-escapes are rejected instead of being kept literally.
    *
    * The body is split on `&`, empty sequences are skipped, and each sequence
    * is split on its *first* `=` into a name and a value. Both are
    * percent-decoded (with `+` meaning a space) and then decoded as UTF-8.
    *
    * @param maxSize the maximum size of the whole body, in bytes
    */
  def parseUrlEncoded[R](
    body: InputStream,
    visitor: FormVisitor[R],
    maxSize: Long = 30*1024, // 30KB, should be enough for most cases and prevents DoS with large form data
  ): R =
    val sequence = new ByteArrayOutputStream()
    var bytesRead = 0L

    var byte = body.read()
    while byte != -1 do
      bytesRead += 1
      if bytesRead > maxSize then
        throw new FormTooLargeException(bytesRead, maxSize)
      if byte == '&' then
        visitSequence(sequence.toByteArray, visitor)
        sequence.reset()
      else
        sequence.write(byte)
      byte = body.read()
    end while

    visitSequence(sequence.toByteArray, visitor)
    visitor.visitEnd()
  end parseUrlEncoded

  /** Visits one `name=value` sequence of a url-encoded body. */
  private def visitSequence(bytes: Array[Byte], visitor: FormVisitor[?]): Unit =
    if bytes.length > 0 then
      val eq = bytes.indexOf('='.toByte)
      val (nameEnd, valueStart) = if eq < 0 then (bytes.length, bytes.length) else (eq, eq + 1)
      visitor.visitField(
        name = percentDecode(bytes, 0, nameEnd),
        value = percentDecode(bytes, valueStart, bytes.length)
      )

  /** Decodes `+` as a space and `%XX` escapes as bytes, then decodes the
    * result as UTF-8. Invalid UTF-8 is replaced with U+FFFD, as specified by
    * WHATWG. */
  private def percentDecode(bytes: Array[Byte], from: Int, until: Int): String =
    val out = new Array[Byte](until - from)
    var n = 0
    var i = from
    while i < until do
      bytes(i) match
        case '+' =>
          out(n) = ' '
          i += 1
        case '%' =>
          val hi = if i + 2 < until then hexValue(bytes(i + 1)) else -1
          val lo = if i + 2 < until then hexValue(bytes(i + 2)) else -1
          if hi < 0 || lo < 0 then
            throw new InvalidFormEncodingException("Invalid URL encoding")
          out(n) = ((hi << 4) | lo).toByte
          i += 3
        case b =>
          out(n) = b
          i += 1
      n += 1
    new String(out, 0, n, UTF_8)

  private def hexValue(b: Byte): Int =
    if b >= '0' && b <= '9' then b - '0'
    else if b >= 'a' && b <= 'f' then b - 'a' + 10
    else if b >= 'A' && b <= 'F' then b - 'A' + 10
    else -1

  /** Parses a `multipart/form-data` body.
    *
    * @param maxSize the maximum number of bytes of everything except file
    *   contents: part headers, boundaries and field values.
    * @param maxUploadSize the maximum number of bytes of all file contents
    *   together.
    */
  def parseMultipart[R](
    body: InputStream,
    boundary: String,
    visitor: FormVisitor[R],
    maxSize: Long = 10*1024,
    maxUploadSize: Long = 100*1024*1024,
  ): R =
    val boundaryBytes = s"--$boundary".getBytes(US_ASCII)

    var byte = body.read()

    // Tracks bytes consumed for non-file content (headers, field values, boundary overhead)
    var nonFileBytesRead = 0L

    // Tracks bytes of file contents, over all file parts
    var uploadBytesRead = 0L

    val buffer = new ByteArrayOutputStream()

    var name: String = ""
    var fileName: String = null

    // Reads the next byte from body, counting it against the non-file limit
    def readNext(): Unit =
      byte = body.read()
      nonFileBytesRead += 1
      if nonFileBytesRead > maxSize then
        throw new FormTooLargeException(nonFileBytesRead, maxSize)

    // Tries to consume the given string exactly. Reads the first char from the
    // current byte, not calling readNext first. Returns false immediately if
    // any char doesn't match.
    def expect(str: String): Boolean =
      var i = 0
      while i < str.length && byte != -1 do
        if byte != str.charAt(i) then return false
        i += 1
        readNext()
      i == str.length

    // Reads one header line into `buffer`, without its CRLF. Returns false at
    // the blank line which ends the headers.
    def readHeaderLine(): Boolean =
      buffer.reset()
      while byte != -1 && byte != '\r' do
        buffer.write(byte)
        readNext()
      if !expect("\r\n") then
        throw new InvalidFormEncodingException("Expected CRLF after part header")
      buffer.size() > 0

    def parseHeaders(): Unit =
      var disposition: String = null
      while readHeaderLine() do
        // Header values are raw UTF-8 in practice: browsers send field names
        // and filenames that way.
        val line = buffer.toString(UTF_8)
        val colon = line.indexOf(':')
        if colon > 0 && line.substring(0, colon).trim.equalsIgnoreCase("content-disposition") then
          disposition = line.substring(colon + 1)

      if disposition == null then
        throw new InvalidFormEncodingException("Expected Content-Disposition header")
      val (dispositionType, params) = parseHeaderValue(disposition)
      if !dispositionType.equalsIgnoreCase("form-data") then
        throw new InvalidFormEncodingException("Expected Content-Disposition: form-data")
      name = params.get("name") match
        case Some(n) => decodeMultipartName(n)
        case None    => throw new InvalidFormEncodingException("Expected name parameter in Content-Disposition")
      // `filename*` (RFC 5987) is deliberately ignored: RFC 7578 forbids it in
      // multipart/form-data, and browsers send non-ASCII filenames as raw UTF-8.
      fileName = params.get("filename").map(decodeMultipartName).orNull
    end parseHeaders

    // Parse part content until the next boundary, writing bytes to `out`.
    // `limit` is the max number of bytes that may be written; exceeding it
    // throws FormTooLargeException, reporting `used + bytes written` against
    // `max`. Sets `partSize`, and returns true if the final boundary was
    // reached, false if more parts follow.
    var partSize = 0L
    def parseContent(out: java.io.OutputStream, limit: Long, used: Long, max: Long): Boolean =
      var bytesWritten = 0L

      inline def writeByte(b: Int): Unit =
        if bytesWritten >= limit then
          throw new FormTooLargeException(used + bytesWritten + 1, max)
        out.write(b)
        bytesWritten += 1

      inline def writeBytes(bytes: Array[Byte], offset: Int, length: Int): Unit =
        if bytesWritten + length > limit then
          throw new FormTooLargeException(used + bytesWritten + length, max)
        out.write(bytes, offset, length)
        bytesWritten += length

      var matchedBoundary = false
      while !matchedBoundary && byte != -1 do
        while byte != -1 && byte != '\r' do
          writeByte(byte)
          byte = body.read() // content bytes are counted by the caller's limit
        if byte == '\r' then
          byte = body.read() // consume '\r'
          if byte == '\n' then
            byte = body.read() // consume '\n'
            var i = 0
            matchedBoundary = true
            while matchedBoundary && i < boundaryBytes.length && byte != -1 do
              if byte != boundaryBytes(i) then
                matchedBoundary = false
              else
                i += 1
                byte = body.read()
            if matchedBoundary && i < boundaryBytes.length then
              // the stream ended in the middle of the boundary
              matchedBoundary = false
            if !matchedBoundary then
              // false alarm: the CRLF + partial boundary bytes belong to content
              writeByte('\r')
              writeByte('\n')
              writeBytes(boundaryBytes, 0, i)
          else
            writeByte('\r')
        end if
      end while
      partSize = bytesWritten

      if !matchedBoundary then
        throw new InvalidFormEncodingException("Unexpected end of stream while looking for boundary")

      // Boundary suffix: "--" means it is the final boundary. Whatever follows
      // it (a CRLF and an epilogue, or nothing) is ignored. Otherwise, more
      // parts follow after optional whitespace ("transport padding") and CRLF.
      if expect("--") then
        true
      else
        while byte == ' ' || byte == '\t' do readNext()
        if expect("\r\n") then false
        else throw new InvalidFormEncodingException("Expected CRLF or -- after boundary")
    end parseContent

    if !expect(s"--$boundary") then
      throw new InvalidFormEncodingException("Expected starting boundary")
    // a form without any parts consists of the final boundary only
    var done = expect("--")
    if !done then
      while byte == ' ' || byte == '\t' do readNext()
      if !expect("\r\n") then
        throw new InvalidFormEncodingException("Expected CRLF after starting boundary")

    while !done && byte != -1 do
      parseHeaders()

      if fileName != null then
        // File part: stream content to the visitor's output, limited by the
        // remaining upload budget
        val out = visitor.visitFileBegin(name, fileName)
        try
          done = parseContent(out, maxUploadSize - uploadBytesRead, uploadBytesRead, maxUploadSize)
          uploadBytesRead += partSize
        finally
          visitor.visitFileEnd()
      else
        // Plain field: collect value into buffer, limited by remaining non-file budget
        buffer.reset()
        done = parseContent(buffer, maxSize - nonFileBytesRead, nonFileBytesRead, maxSize)
        nonFileBytesRead += partSize
        visitor.visitField(name, buffer.toString(UTF_8))
    end while

    if !done then
      throw new InvalidFormEncodingException("Unexpected end of stream before final boundary")

    visitor.visitEnd()
  end parseMultipart

  /** Undoes the only escaping browsers apply to field names and filenames in
    * multipart/form-data: LF, CR and `"` are sent as `%0A`, `%0D` and `%22`.
    * Everything else, including `%` and `+`, is sent as is. */
  private def decodeMultipartName(s: String): String =
    if s.indexOf('%') < 0 then s
    else
      val sb = new StringBuilder(s.length)
      var i = 0
      while i < s.length do
        if s.startsWith("%0A", i) then { sb += '\n'; i += 3 }
        else if s.startsWith("%0D", i) then { sb += '\r'; i += 3 }
        else if s.startsWith("%22", i) then { sb += '"'; i += 3 }
        else { sb += s.charAt(i); i += 1 }
      sb.toString

  /** Parses a header value of the form `value; param=token; param="quoted"`,
    * as used by Content-Type and Content-Disposition.
    *
    * Parameter names are lowercased; the first occurrence of a parameter wins.
    * In quoted strings, `\"` stands for `"`, but other backslashes are kept as
    * is: browsers don't escape backslashes in filenames, while some other
    * clients (e.g. curl) escape quotes this way.
    */
  private[forms] def parseHeaderValue(s: String): (String, Map[String, String]) =
    var i = 0
    def skipWhitespace(): Unit =
      while i < s.length && (s.charAt(i) == ' ' || s.charAt(i) == '\t') do i += 1
    def readToken(): String =
      val start = i
      while i < s.length && ";=\" \t".indexOf(s.charAt(i)) < 0 do i += 1
      s.substring(start, i)

    skipWhitespace()
    val value = readToken()
    skipWhitespace()

    val params = collection.mutable.LinkedHashMap.empty[String, String]
    while i < s.length do
      if s.charAt(i) != ';' then
        throw new InvalidFormEncodingException("Malformed header parameters")
      i += 1
      skipWhitespace()
      if i < s.length then // a trailing ';' is tolerated
        val key = readToken().toLowerCase
        skipWhitespace()
        if key.isEmpty || i >= s.length || s.charAt(i) != '=' then
          throw new InvalidFormEncodingException("Malformed header parameters")
        i += 1
        skipWhitespace()
        val paramValue =
          if i < s.length && s.charAt(i) == '"' then
            i += 1
            val sb = new StringBuilder
            while i < s.length && s.charAt(i) != '"' do
              if s.charAt(i) == '\\' && i + 1 < s.length && s.charAt(i + 1) == '"' then
                sb += '"'
                i += 2
              else
                sb += s.charAt(i)
                i += 1
            if i >= s.length then
              throw new InvalidFormEncodingException("Unterminated quoted string in header")
            i += 1 // closing quote
            sb.toString
          else
            readToken()
        if !params.contains(key) then params(key) = paramValue
        skipWhitespace()
    end while
    (value, params.toMap)

  /** Parses form data from the given input stream, invoking the visitor for
    * each field and file. Supports both url-encoded and multipart form data,
    * depending on the content type.
    *
    * @param body the input stream containing the form data
    * @param contentType the value of the request's Content-Type header
    * @param visitor the visitor that will be called for each field and file
    * @param maxSize the maximum size of the url-encoded body, or, for multipart
    *   bodies, of everything except file contents (part headers, boundaries and
    *   field values)
    * @param maxUploadSize the maximum size of all file contents together
    *
    * @throws FormTooLargeException if a limit is exceeded
    * @throws InvalidFormEncodingException if the form data is not properly
    *   encoded, or the content type is not supported
    * @return the result produced by the visitor after parsing is complete
    */
  def parse[R](
    body: InputStream,
    contentType: String,
    visitor: FormVisitor[R],
    maxSize: Long = 30*1024, // 30KB, should be enough for most cases and prevents DoS with large form data
    maxUploadSize: Long = 100*1024*1024,
  ): R =
    val (mediaType, params) = parseHeaderValue(contentType)
    if mediaType.equalsIgnoreCase("application/x-www-form-urlencoded") then
      parseUrlEncoded(body, visitor, maxSize)
    else if mediaType.equalsIgnoreCase("multipart/form-data") then
      val boundary = params.getOrElse(
        "boundary",
        throw new InvalidFormEncodingException("Missing boundary in Content-Type header")
      )
      // RFC 2046: 1 to 70 characters
      if boundary.isEmpty || boundary.length > 70 then
        throw new InvalidFormEncodingException("Invalid boundary in Content-Type header")
      parseMultipart(body, boundary, visitor, maxSize, maxUploadSize)
    else
      throw new InvalidFormEncodingException("Unsupported Content-Type for form parsing")

  def tryParse[R](
    body: InputStream,
    contentType: String,
    visitor: FormVisitor[R],
    maxSize: Long = 30*1024,
    maxUploadSize: Long = 100*1024*1024,
  ): Either[FormParseException, R] =
    try
      Right(parse(body, contentType, visitor, maxSize, maxUploadSize))
    catch
      case e: FormParseException => Left(e)
