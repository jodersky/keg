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

  /** Reads and parses a JSON body. Throws a `keg.HttpException` with code 400
    * for invalid JSON (and the body throws one with 413 for a body over the
    * limit).
    */
  protected def readJson[A](req: Request)(parse: Array[Byte] => A): A =
    // Read the body before parsing, so that a body which is too large is
    // reported as such: the parser would wrap the exception thrown by the
    // stream.
    val bytes = req.bytes(keg.model.BodyOptions(maxSize = limits.maxBodySize))
    try parse(bytes)
    catch
      case e: (ujson.ParsingFailedException | upickle.core.AbortException) =>
        throw keg.model.HttpException(400, s"Invalid JSON: ${e.getMessage}")
      // upickle wraps errors in a TraceException, whose message is only the
      // path in the JSON document at which the error occurred
      case e: upickle.core.TraceVisitor.TraceException =>
        e.getCause match
          case e: (ujson.ParsingFailedException | upickle.core.AbortException) =>
            throw keg.model.HttpException(400, s"Invalid JSON: ${e.getMessage}")
          case _ => throw e

  given jsonFromRequest[A](using upickle.default.Reader[A]): FromBody[A] with
    def fromRequest(req: Request, ctx: Context): Either[Reply, A] =
      Right(readJson(req)(upickle.default.read[A](_)))
