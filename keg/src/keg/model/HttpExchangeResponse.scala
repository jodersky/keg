package keg.model

/** Handle the exchange with keg-httpd directly, for what keg doesn't offer
  * (e.g. trailers, full duplex streaming, or a protocol on a tunnel).
  *
  * The request has been routed and decoded by keg; `exchange` then reads the
  * request and writes the response itself, as an httpd handler would. If the
  * body has already been opened through keg's `Request` (e.g. by a
  * `FromRequest`), it can't be opened again. The session and flash, and
  * anything interceptors add to responses, don't apply.
  */
class HttpExchangeResponse(val exchange: (keg.httpd.Request, keg.httpd.Response) => Unit)
