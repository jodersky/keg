package loadtest

val transports: Map[String, keg.transport.Transport] = Map(
  "undertow" -> keg.transport.UndertowTransport,
  "httpd" -> keg.transport.httpd.HttpdTransport
)

val defaultTransport = "httpd"
