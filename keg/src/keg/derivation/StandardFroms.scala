package keg.derivation

import keg.model.{BodyOptions, Request}
import java.io.InputStream

/** Maximum sizes of request bodies, used by the standard `FromRequest`s of a
  * config trait. Override `limits` in a config trait to change them.
  *
  * @param maxBodySize the maximum size of bodies read as a whole or as a
  *   stream: `String`, `Array[Byte]`, `InputStream`, `geny.Readable` and JSON
  * @param maxFormSize the maximum size of url-encoded forms, and of everything
  *   except file contents in multipart forms (part headers and field values)
  * @param maxUploadSize the maximum size of all files of a multipart form
  *   together
  */
case class BodyLimits(
    maxBodySize: Long = 30 * 1024,
    maxFormSize: Long = 30 * 1024,
    maxUploadSize: Long = 100 * 1024 * 1024
)

trait StandardFroms extends LowPriorityFroms:

  /** The maximum sizes of request bodies read by the standard `FromRequest`s.
    *
    * Override it to change them for all endpoints of this config trait, e.g.
    * `override def limits = super.limits.copy(maxUploadSize = 1L << 30)`. To
    * change them for only some endpoints, use a second config object for
    * those, since endpoints use the `FromRequest`s of the object they are
    * annotated with (`@uploads.post` vs `@app.post`).
    */
  def limits: BodyLimits = BodyLimits()

  given StringFromPath: FromPath[String] with
    def fromPath(path: String, ctx: Context): Either[Reply, String] = Right(path)

  given ByteFromPath: FromPath[Byte] with
    def fromPath(path: String, ctx: Context): Either[Reply, Byte] =
      try Right(path.toByte)
      catch case _: NumberFormatException => keg.abort(400, "Invalid byte in path")

  given ShortFromPath: FromPath[Short] with
    def fromPath(path: String, ctx: Context): Either[Reply, Short] =
      try Right(path.toShort)
      catch case _: NumberFormatException => keg.abort(400, "Invalid short integer in path")

  given IntFromPath: FromPath[Int] with
    def fromPath(path: String, ctx: Context): Either[Reply, Int] =
      try Right(path.toInt)
      catch case _: NumberFormatException => keg.abort(400, "Invalid integer in path")

  given LongFromPath: FromPath[Long] with
    def fromPath(path: String, ctx: Context): Either[Reply, Long] =
      try Right(path.toLong)
      catch case _: NumberFormatException => keg.abort(400, "Invalid long integer in path")

  given FloatFromPath: FromPath[Float] with
    def fromPath(path: String, ctx: Context): Either[Reply, Float] =
      try Right(path.toFloat)
      catch case _: NumberFormatException => keg.abort(400, "Invalid float in path")

  given DoubleFromPath: FromPath[Double] with
    def fromPath(path: String, ctx: Context): Either[Reply, Double] =
      try Right(path.toDouble)
      catch case _: NumberFormatException => keg.abort(400, "Invalid double in path")

  given BooleanFromPath: FromPath[Boolean] with
    def fromPath(path: String, ctx: Context): Either[Reply, Boolean] =
      path.toLowerCase() match
        case "true"  => Right(true)
        case "false" => Right(false)
        case _       => keg.abort(400, "Invalid boolean in path")

  given UUIDFromPath: FromPath[java.util.UUID] with
    def fromPath(path: String, ctx: Context): Either[Reply, java.util.UUID] =
      try Right(java.util.UUID.fromString(path))
      catch case _: IllegalArgumentException => keg.abort(400, "Invalid UUID in path")

  given RequestFromRequest: FromRequest[Request] with
    def fromRequest(req: Request, ctx: Context): Either[Reply, Request] = Right(req)

  given ContextFromRequest: FromRequest[Context] with
    def fromRequest(req: Request, ctx: Context): Either[Reply, Context] = Right(ctx)

  given FormFromRequest: FromBody[keg.forms.FormData] with
    def fromRequest(req: Request, ctx: Context): Either[Reply, keg.forms.FormData] =
      val visitor = new keg.forms.FormDataVisitor()

      try
        keg.forms.FormParser.tryParse(
          req.body(formBodyOptions),
          req.headers.get("content-type").getOrElse("application/x-www-form-urlencoded"),
          visitor,
          maxSize = limits.maxFormSize,
          maxUploadSize = limits.maxUploadSize
        ) match
          case Left(_: keg.forms.FormParser.FormTooLargeException) =>
            keg.abort(413, "Form part is too large")
          case Left(e: keg.forms.FormParser.InvalidFormEncodingException) =>
            keg.abort(400, s"form data is malformed: ${e.getMessage}")
          case Right(data)    =>
            Right(data)
      catch case _: UnsupportedOperationException =>
        // TODO: make this error handling more robust
        keg.abort(400, "Multipart form data is not supported by this endpoint")

  /** Forms: the parser checks the limits of each part, `limits.maxFormSize`
    * and `limits.maxUploadSize`; together they bound the whole body.
    */
  private def formBodyOptions = BodyOptions(maxSize = limits.maxFormSize + limits.maxUploadSize)

  /** Directory for storing uploaded files. */
  def uploadDir: java.nio.file.Path = keg.model.UploadFormData.defaultDir

  given UploadFormFromRequest: FromBody[keg.model.UploadFormData] with
    def fromRequest(req: Request, ctx: Context): Either[Reply, keg.model.UploadFormData] =
      val visitor = new keg.model.UploadFormData.Builder(uploadDir, req.scope)
      keg.forms.FormParser.tryParse(
        req.body(formBodyOptions),
        req.headers.get("content-type").getOrElse("application/x-www-form-urlencoded"),
        visitor,
        maxSize = limits.maxFormSize,
        maxUploadSize = limits.maxUploadSize
      ) match
        case Left(_: keg.forms.FormParser.FormTooLargeException) =>
          keg.abort(413, "Upload form part is too large")
        case Left(_: keg.forms.FormParser.InvalidFormEncodingException) =>
          keg.abort(400, "Upload form data is malformed")
        case Right(data)    =>
          Right(data)

  given StringFromRequest: FromBody[String] with
    def fromRequest(req: Request, ctx: Context): Either[Reply, String] =
      Right(req.text(BodyOptions(maxSize = limits.maxBodySize)))

  given ByteArrayFromRequest: FromBody[Array[Byte]] with
    def fromRequest(req: Request, ctx: Context): Either[Reply, Array[Byte]] =
      Right(req.bytes(BodyOptions(maxSize = limits.maxBodySize)))

  given ReadableFromRequest: FromBody[geny.Readable] with
    def fromRequest(req: Request, ctx: Context): Either[Reply, geny.Readable] =
      val readable = new geny.Readable:
        def readBytesThrough[T](f: InputStream => T): T = f(req.body(BodyOptions(maxSize = limits.maxBodySize)))
      Right(readable)

  given InputStreamFromRequest: FromBody[InputStream] with
    def fromRequest(req: Request, ctx: Context): Either[Reply, InputStream] =
      Right(req.body(BodyOptions(maxSize = limits.maxBodySize)))
