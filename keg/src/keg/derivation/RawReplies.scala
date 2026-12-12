package keg.derivation

import keg.model.HttpExchangeResponse
import keg.model.Response
import keg.model.WsResponse
import keg.model.RawResponse
import keg.model.Data

/** The built-in `ToResponse` instances other than JSON, see `RawReplies`.
  *
  * They are defined in a trait below `RawReplies`, so that the JSON instance
  * wins for types which also have a conversion to `Data`, e.g. `ujson.Obj`.
  */
trait LowPriorityReplies extends BaseApi:
  type Reply = RawResponse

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

/** Raw replies: a config trait whose endpoints produce `RawResponse`s, with
  * the built-in `ToResponse` instances (`String`, `Array[Byte]`,
  * `Response[A]`, JSON, ...).
  *
  * A config trait with a different `Reply` leaves this trait out, and defines
  * its own `ToResponse` instances.
  */
trait RawReplies extends LowPriorityReplies:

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
