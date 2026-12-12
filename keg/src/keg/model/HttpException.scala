package keg.model

/** An error to report to the client, with its HTTP status code.
  *
  * The message is meant for the client, and is shown to it by the server's
  * default `handleError`; it defaults to the code's reason phrase, e.g. "Not
  * Found". It may echo input from the client: escape it when rendering it in
  * HTML.
  *
  * Thrown by `keg.abort`, by the built-in parameter instances for an invalid
  * parameter, by the request's body for a body over its maximum size (413),
  * and by the server for a request it can't route (404, 405).
  */
class HttpException(val code: Int, val message: String) extends Exception(message):
  def this(code: Int) = this(code, HttpException.reasonPhrase(code))
  override def toString = s"HttpException($code, $message)"

object HttpException:

  /** The reason phrase of a status code, e.g. "Not Found" for 404. */
  def reasonPhrase(code: Int): String = ReasonPhrases.getOrElse(code, "Unknown Status")

  private val ReasonPhrases = Map(
    100 -> "Continue",
    101 -> "Switching Protocols",
    102 -> "Processing",
    200 -> "OK",
    201 -> "Created",
    202 -> "Accepted",
    203 -> "Non-Authoritative Information",
    204 -> "No Content",
    205 -> "Reset Content",
    206 -> "Partial Content",
    207 -> "Multi-Status",
    208 -> "Already Reported",
    226 -> "IM Used",
    300 -> "Multiple Choices",
    301 -> "Moved Permanently",
    302 -> "Found",
    303 -> "See Other",
    304 -> "Not Modified",
    305 -> "Use Proxy",
    307 -> "Temporary Redirect",
    308 -> "Permanent Redirect",
    400 -> "Bad Request",
    401 -> "Unauthorized",
    402 -> "Payment Required",
    403 -> "Forbidden",
    404 -> "Not Found",
    405 -> "Method Not Allowed",
    406 -> "Not Acceptable",
    407 -> "Proxy Authentication Required",
    408 -> "Request Timeout",
    409 -> "Conflict",
    410 -> "Gone",
    411 -> "Length Required",
    412 -> "Precondition Failed",
    413 -> "Payload Too Large",
    414 -> "Request-URI Too Long",
    415 -> "Unsupported Media Type",
    416 -> "Requested Range Not Satisfiable",
    417 -> "Expectation Failed",
    418 -> "I'm a teapot",
    421 -> "Misdirected Request",
    422 -> "Unprocessable Entity",
    423 -> "Locked",
    424 -> "Failed Dependency",
    425 -> "Too Early",
    426 -> "Upgrade Required",
    428 -> "Precondition Required",
    429 -> "Too Many Requests",
    431 -> "Request Header Fields Too Large",
    451 -> "Unavailable For Legal Reasons",
    500 -> "Internal Server Error",
    501 -> "Not Implemented",
    502 -> "Bad Gateway",
    503 -> "Service Unavailable",
    504 -> "Gateway Timeout",
    505 -> "HTTP Version Not Supported",
    506 -> "Variant Also Negotiates",
    507 -> "Insufficient Storage",
    508 -> "Loop Detected",
    510 -> "Not Extended",
    511 -> "Network Authentication Required"
  )


/** Aborts the current request with an error, see `HttpException`. */
def abort(code: Int): Nothing = throw HttpException(code)

/** Aborts the current request with an error and a message for the client, see
  * `HttpException`.
  */
def abort(code: Int, message: String): Nothing = throw HttpException(code, message)
