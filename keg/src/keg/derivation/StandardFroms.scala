package keg.derivation

import keg.model.{BodyOptions, HttpExchangeResponse, Request}
import keg.model.Response
import keg.model.WsResponse
import keg.model.RawResponse
import keg.model.Data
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
    def fromPath(path: String, ctx: Context): Result[String] = Result.Continue(path)

  given ByteFromPath: FromPath[Byte] with
    def fromPath(path: String, ctx: Context): Result[Byte] =
      try Result.Continue(path.toByte)
      catch case _: NumberFormatException => Result.Abort(400, "Invalid byte in path")

  given ShortFromPath: FromPath[Short] with
    def fromPath(path: String, ctx: Context): Result[Short] =
      try Result.Continue(path.toShort)
      catch case _: NumberFormatException => Result.Abort(400, "Invalid short integer in path")

  given IntFromPath: FromPath[Int] with
    def fromPath(path: String, ctx: Context): Result[Int] =
      try Result.Continue(path.toInt)
      catch case _: NumberFormatException => Result.Abort(400, "Invalid integer in path")

  given LongFromPath: FromPath[Long] with
    def fromPath(path: String, ctx: Context): Result[Long] =
      try Result.Continue(path.toLong)
      catch case _: NumberFormatException => Result.Abort(400, "Invalid long integer in path")

  given FloatFromPath: FromPath[Float] with
    def fromPath(path: String, ctx: Context): Result[Float] =
      try Result.Continue(path.toFloat)
      catch case _: NumberFormatException => Result.Abort(400, "Invalid float in path")

  given DoubleFromPath: FromPath[Double] with
    def fromPath(path: String, ctx: Context): Result[Double] =
      try Result.Continue(path.toDouble)
      catch case _: NumberFormatException => Result.Abort(400, "Invalid double in path")

  given BooleanFromPath: FromPath[Boolean] with
    def fromPath(path: String, ctx: Context): Result[Boolean] =
      path.toLowerCase() match
        case "true"  => Result.Continue(true)
        case "false" => Result.Continue(false)
        case _       => Result.Abort(400, "Invalid boolean in path")

  given UUIDFromPath: FromPath[java.util.UUID] with
    def fromPath(path: String, ctx: Context): Result[java.util.UUID] =
      try Result.Continue(java.util.UUID.fromString(path))
      catch case _: IllegalArgumentException => Result.Abort(400, "Invalid UUID in path")

  given RequestFromRequest: FromRequest[Request] with
    def fromRequest(req: Request, ctx: Context): Result[Request] = Result.Continue(req)

  given ContextFromRequest: FromRequest[Context] with
    def fromRequest(req: Request, ctx: Context): Result[Context] = Result.Continue(ctx)

  given FormFromRequest: FromRequest[keg.forms.FormData] with
    def fromRequest(req: Request, ctx: Context): Result[keg.forms.FormData] =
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
            Result.Abort(413, "Form part is too large")
          case Left(e: keg.forms.FormParser.InvalidFormEncodingException) =>
            Result.Abort(400, s"form data is malformed: ${e.getMessage}")
          case Right(data)    =>
            Result.Continue(data)
      catch case _: UnsupportedOperationException =>
        // TODO: make this error handling more robust
        Result.Abort(400, "Multipart form data is not supported by this endpoint")

  /** Forms: the parser checks the limits of each part, `limits.maxFormSize`
    * and `limits.maxUploadSize`; together they bound the whole body.
    */
  private def formBodyOptions = BodyOptions(maxSize = limits.maxFormSize + limits.maxUploadSize)

  /** Directory for storing uploaded files. */
  def uploadDir: java.nio.file.Path = keg.model.UploadFormData.defaultDir

  given UploadFormFromRequest: FromRequest[keg.model.UploadFormData] with
    def fromRequest(req: Request, ctx: Context): Result[keg.model.UploadFormData] =
      val visitor = new keg.model.UploadFormData.Builder(uploadDir, req.scope)
      keg.forms.FormParser.tryParse(
        req.body(formBodyOptions),
        req.headers.get("content-type").getOrElse("application/x-www-form-urlencoded"),
        visitor,
        maxSize = limits.maxFormSize,
        maxUploadSize = limits.maxUploadSize
      ) match
        case Left(_: keg.forms.FormParser.FormTooLargeException) =>
          Result.Abort(413, "Upload form part is too large")
        case Left(_: keg.forms.FormParser.InvalidFormEncodingException) =>
          Result.Abort(400, "Upload form data is malformed")
        case Right(data)    =>
          Result.Continue(data)

  given StringFromRequest: FromRequest[String] with
    def fromRequest(req: Request, ctx: Context): Result[String] =
      try Result.Continue(req.text(BodyOptions(maxSize = limits.maxBodySize)))
      catch case e: Exception => bodyFailure(e, "Invalid request body")

  given ByteArrayFromRequest: FromRequest[Array[Byte]] with
    def fromRequest(req: Request, ctx: Context): Result[Array[Byte]] =
      try Result.Continue(req.bytes(BodyOptions(maxSize = limits.maxBodySize)))
      catch case e: Exception => bodyFailure(e, "Invalid request body")

  given ReadableFromRequest: FromRequest[geny.Readable] with
    def fromRequest(req: Request, ctx: Context): Result[geny.Readable] =
      val readable = new geny.Readable:
        def readBytesThrough[T](f: InputStream => T): T = f(req.body(BodyOptions(maxSize = limits.maxBodySize)))
      Result.Continue(readable)

  given InputStreamFromRequest: FromRequest[InputStream] with
    def fromRequest(req: Request, ctx: Context): Result[InputStream] =
      try Result.Continue(req.body(BodyOptions(maxSize = limits.maxBodySize)))
      catch case e: Exception => bodyFailure(e, "Invalid request body")

  given dataToResponse: ToResponse[Data] with
    def toResponse(data: Data, ctx: Context): RawResponse = Response(data)

  given dataableToResponse[A](using c: Conversion[A, Data]): ToResponse[A] with
    def toResponse(data: A, ctx: Context): RawResponse = Response(c(data))

  // if we can return an A, we should be able to return a Response[A]
  given returnable[A](using f: ToResponse[A]): ToResponse[Response[A]] with
    def toResponse(response: Response[A], ctx: Context) =
      f.toResponse(response.data, ctx) match
        case r: Response[Data] => response.copy(data = r.data)
        case other => other

  given wsToResponse: ToResponse[WsResponse] with
    def toResponse(ws: WsResponse, ctx: Context) = ws

  given exchangeToResponse: ToResponse[HttpExchangeResponse] with
    def toResponse(exchange: HttpExchangeResponse, ctx: Context) = exchange

  given RawResponseToResponse: ToResponse[keg.model.RawResponse] with
    def toResponse(response: keg.model.RawResponse, ctx: Context): RawResponse = response
