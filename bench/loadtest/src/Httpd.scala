package loadtest

import java.net.URLDecoder
import keg.httpd.*
import Endpoints.*

/** keg's HTTP server on its own: a virtual thread per connection (and per
  * HTTP/2 stream), and blocking handlers.
  *
  * Besides the common endpoints, it implements those of keg's features by
  * hand, the way an application without a framework would, to tell what keg
  * costs on top:
  *
  *   - `GET /params/<id>/<name>`: path parameters
  *   - `GET /query?id=<id>&name=<name>`: query parameters
  *   - `POST /json`: a JSON object read and written back
  *   - `GET /r<i>/<id>`: one route among [[Endpoints.RouteCount]]
  */
object Httpd:
  def start(config: Config): Unit =
    val handler: (Request, Response) => Unit = (req, res) =>
      val target = req.target()
      val q = target.indexOf('?')
      val path = if q < 0 then target else target.substring(0, q)
      (req.method(), path) match
        case ("GET", "/plaintext") => send(res, Text, Hello)
        case ("POST", "/echo") =>
          val in = req.body()
          val body = try in.readAllBytes() finally in.close()
          send(res, Binary, body)
        case ("GET", "/wait") =>
          Thread.sleep(config.waitMillis)
          send(res, Text, Ok)
        case ("GET", s"/params/$id/$name") =>
          send(res, Text, s"${id.toInt} ${URLDecoder.decode(name, "UTF-8")}".getBytes("UTF-8"))
        case ("GET", "/query") =>
          val params = query(if q < 0 then "" else target.substring(q + 1))
          send(res, Text, s"${params("id").toInt} ${params("name")}".getBytes("UTF-8"))
        case ("POST", "/json") =>
          val in = req.body()
          val msg = try upickle.default.read[Message](in) finally in.close()
          send(res, Json, upickle.default.writeToByteArray(msg))
        case ("GET", s"/r$i/$id") if i.toIntOption.exists(n => n >= 0 && n < RouteCount) =>
          send(res, Text, s"$i ${id.toInt}".getBytes("UTF-8"))
        case _ =>
          res.status(404)
          send(res, Text, NotFound)
    HttpServer(
      handler,
      Seq(Listener.Tcp("::", config.port)),
      ServerConfig(maxConnections = config.maxConnections)
    ).start()

  private def send(res: Response, contentType: String, body: Array[Byte]): Unit =
    res.header("content-type", contentType)
    res.contentLength(body.length.toLong)
    val out = res.body()
    out.write(body)
    out.close()

  private def query(s: String): Map[String, String] =
    s.split('&').iterator.filter(_.nonEmpty).map { kv =>
      kv.indexOf('=') match
        case -1 => URLDecoder.decode(kv, "UTF-8") -> ""
        case i => URLDecoder.decode(kv.substring(0, i), "UTF-8") -> URLDecoder.decode(kv.substring(i + 1), "UTF-8")
    }.toMap
