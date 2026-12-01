package keg.derivation

import keg.model.Request
import keg.model.Response
import keg.model.RawResponse
import keg.model.Data

trait ExtraFroms extends StandardFroms:

  given jsonValueFromRequest: FromRequest[ujson.Value] with
    def fromRequest(req: Request, ctx: Context): Result[ujson.Value] =
      try
        // Read the body before parsing, so that a body which is too large is
        // reported as such (413) rather than as a parse error: the parser
        // would wrap the exception thrown by the stream.
        val json = ujson.read(req.bytes(limits.maxBodySize))
        Result.Continue(json)
      catch
        case e: keg.main.AbortException => Result.Abort(e.code, e.message) // e.g. too large
        case e: ujson.ParseException =>
          Result.Abort(400, s"Invalid JSON: ${e.getMessage}")
        case e: Exception =>
          Result.Abort(400, s"Error reading request body: ${e.getMessage}")

  given jsonObjFromRequest: FromRequest[ujson.Obj] with
    def fromRequest(req: Request, ctx: Context): Result[ujson.Obj] =
      jsonValueFromRequest.fromRequest(req, ctx).flatMap: value =>
        value match
          case obj: ujson.Obj => Result.Continue(obj)
          case _ => Result.Abort(400, "Expected JSON object")

  given jsonArrFromRequest: FromRequest[ujson.Arr] with
    def fromRequest(req: Request, ctx: Context): Result[ujson.Arr] =
      jsonValueFromRequest.fromRequest(req, ctx).flatMap: value =>
        value match
          case arr: ujson.Arr => Result.Continue(arr)
          case _ => Result.Abort(400, "Expected JSON array")

  given jsonableToResponse[A](
    using upickle.default.Writer[A],
    A <:< Product // we require A to be a Product (i.e., case class or tuple) to avoid accidentally picking this instance for types that have a Writer but aren't meant to be serialized as JSON objects
  ): ToResponse[A] with
    def toResponse(value: A, ctx: Context): RawResponse =
      val jsonData = new Data:
        override def write(output: java.io.OutputStream): Unit =
          upickle.default.stream(value).writeBytesTo(output)

        override def headers: Seq[(String, String)] = Seq(
          "Content-Type" -> "application/json; charset=UTF-8"
        )

        def contentLength = None // we don't know the content length in advance since we're streaming

      Response(jsonData)
