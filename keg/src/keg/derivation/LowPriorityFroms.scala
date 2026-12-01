package keg.derivation

import keg.model.Request

/** The generic JSON `FromRequest`, which applies to every type with a upickle
  * `Reader`.
  *
  * It is defined in a trait *below* StandardFroms on purpose. Types such as
  * String and Array[Byte] have a Reader too, but StandardFroms has dedicated
  * instances for them, which read the raw body. Since Scala 3.7, a given
  * defined in a subtrait wins over one with a more specific type in a parent
  * trait, so if this one were defined in a subtrait of StandardFroms (as it
  * used to be), a String parameter would be parsed as JSON.
  */
trait LowPriorityFroms extends BaseApi:

  /** The maximum sizes of request bodies, see `StandardFroms.limits`. */
  def limits: BodyLimits

  given jsonFromRequest[A](using upickle.default.Reader[A]): FromRequest[A] with
    def fromRequest(req: Request, ctx: Context): Result[A] =
      try
        // read the body first, see jsonValueFromRequest
        val obj = upickle.default.read[A](req.bytes(limits.maxBodySize))
        Result.Continue(obj)
      catch
        case e: keg.main.AbortException => Result.Abort(e.code, e.message) // e.g. too large
        case e: upickle.core.AbortException =>
          Result.Abort(400, s"Invalid JSON: ${e.getMessage}")
        case e: Exception =>
          Result.Abort(400, s"Error reading request body: ${e.getMessage}")
