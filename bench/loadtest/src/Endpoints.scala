package loadtest

/** What the endpoints answer, shared by the bare servers. Every server
  * implements `GET /plaintext`, `POST /echo` and `GET /wait`; bare httpd and
  * keg also implement the endpoints that exercise framework features (see
  * [[Httpd]] and [[KegServer]]).
  */
object Endpoints:
  val Hello: Array[Byte] = "Hello, World!".getBytes("UTF-8")
  val Ok: Array[Byte] = "ok".getBytes("UTF-8")
  val NotFound: Array[Byte] = "not found".getBytes("UTF-8")
  val Text = "text/plain; charset=UTF-8"
  val Binary = "application/octet-stream"
  val Json = "application/json"

  /** The number of extra routes of the routing endpoint, `/r<i>/<id>`. */
  val RouteCount = 100

  case class Message(id: Int, name: String) derives upickle.default.ReadWriter
