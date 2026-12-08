package loadtest

import java.util.concurrent.CountDownLatch

/** Starts one server under test:
  *
  * {{{
  * java -jar out.jar <server> [--port 8080] [--max-connections 10000] [--wait-ms 10]
  * }}}
  *
  * Once it accepts connections, it prints a single line starting with
  * "listening on". With BENCH_STATS set to a path, it also appends a line of
  * JVM statistics to that file every 100 ms, see [[Stats]].
  */
@main def main(args: String*): Unit =
  if args.isEmpty || args.contains("--help") then
    println(s"usage: <server> [--port N] [--max-connections N] [--wait-ms N]\nservers: ${Servers.keys.mkString(", ")}")
    sys.exit(if args.isEmpty then 2 else 0)
  val server = args.head
  val options = args.tail.grouped(2).map {
    case Seq(k, v) if k.startsWith("--") => k.drop(2) -> v
    case other => fail(s"invalid arguments: ${other.mkString(" ")}")
  }.toMap
  val unknown = options.keySet -- Set("port", "max-connections", "wait-ms")
  if unknown.nonEmpty then fail(s"unknown options: ${unknown.mkString(", ")}")
  val config = Config(
    port = options.get("port").fold(8080)(_.toInt),
    maxConnections = options.get("max-connections").fold(10_000)(_.toInt),
    waitMillis = options.get("wait-ms").fold(10)(_.toInt)
  )
  val start = Servers.getOrElse(server, fail(s"unknown server '$server', available: ${Servers.keys.mkString(", ")}"))
  start(config)
  Stats.start()
  println(s"listening on $server port ${config.port}")
  System.out.flush()
  CountDownLatch(1).await() // until killed

private def fail(message: String): Nothing =
  System.err.println(message)
  sys.exit(2)

case class Config(port: Int, maxConnections: Int, waitMillis: Int)

val Servers: Map[String, Config => Unit] = Map(
  "httpd" -> Httpd.start,
  "undertow" -> UndertowServer.start,
  "netty" -> NettyServer.start,
  "helidon" -> HelidonServer.start,
  "keg" -> KegServer.start
)
