package loadtest.kegapp

import loadtest.Endpoints.{Message, RouteCount}

// The endpoints of keg on httpd, written as an application would. Those that
// bare httpd also has answer the same; compare with it to measure what keg
// costs. Note that keg streams JSON responses (chunked, no Content-Length).

@volatile private[loadtest] var waitMillis = 10

@keg.get("/plaintext")
def plaintext() = "Hello, World!"

@keg.post("/echo")
def echo(req: keg.Request) = req.bytes()

@keg.get("/wait")
def waitEndpoint() =
  Thread.sleep(waitMillis)
  "ok"

@keg.get("/params/:id/:name")
def params(id: Int, name: String) = s"$id $name"

@keg.get("/query")
def query(req: keg.Request) = s"${req.params("id").toInt} ${req.params("name")}"

@keg.post("/json")
def json(message: Message) = message

// keg only: a signed session cookie, as set by /login
@keg.get("/session")
def session(req: keg.Request) = req.session.getOrElse("user", "anonymous")

@keg.post("/login")
def login() = keg.Response("ok", session = Map("user" -> "alice"))

val routes: Seq[keg.model.Route] =
  keg.routes() ++ Seq.tabulate(RouteCount)(i =>
    keg.Endpoint(s"/r$i/:id", invoke = req => keg.Response(s"$i ${req.pathParams("id").toInt}"))
  )
