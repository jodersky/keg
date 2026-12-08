package loadtest

val transports: Map[String, keg.transport.Transport] = Map(
  "httpd" -> keg.transport.httpd.HttpdTransport
)

val defaultTransport = "httpd"
