package keg.derivation

inline def routes(): Seq[keg.model.Route] = ${keg.derivation.routesImpl()}

/** What a `FromRequest` reports when reading the request body fails: 413 for
  * a body over the limit; nothing (the exception is rethrown, for the server)
  * when the client is gone or too slow; else a 400 with `message`.
  */
private[derivation] def bodyFailure(e: Exception, message: => String): Result[Nothing] = e match
  case e: keg.httpd.PayloadTooLargeException =>
    Result.Abort(413, s"Request body exceeds the maximum size of ${e.limit} bytes")
  case _: (keg.httpd.ConnectionClosedException | keg.httpd.StreamResetException |
      keg.httpd.IoTimeoutException) =>
    throw e
  case _ => Result.Abort(400, message)
