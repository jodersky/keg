# keg

A small web framework, merging ideas from
[flask](https://flask.palletsprojects.com/en/stable/),
[rocket](https://rocket.rs/) and especially reusing many ideas from
[cask](https://github.com/com-lihaoyi/cask).



```scala
@keg.post("/hello/:n")
def hello(n: Int, req: keg.Request) =
  s"hello ${req.text()}\n" * n

val server = keg.Server(keg.routes())

@main
def main() =
  server.start()
```


```
$ curl "http://localhost:8080/hello/5" -d "alice"
hello alice
hello alice
hello alice
hello alice
hello alice
```


Keg aims to make writing HTTP applications in Scala a breeze. It is designed for
writing full classic web apps or specialized application programming interfaces
(APIs) alike. It includes most features you'd expect in a web server, yet stays
minimal and strives to make development fun. It should feel ergonomic and not
impose how you build your application.

Keg is NOT a full-featured framework, which imposes an application structure,
such as Django or Play! You can use it as a library if you like.

## Installation

Keg is published to Maven Central. With [Mill](https://mill-build.org), add it
to your module's dependencies:

```scala
mvn"io.crashbox::keg::0.3.0"
```

Keg is available for Scala on the JVM and Native (see below on limitations of
the native HTTP backend).

Optional extras, such as metrics and request logging interceptors, are in a
separate artifact:

```scala
mvn"io.crashbox::keg-contrib:0.3.0"
```

## Feature overview

- [Basics](#basics)
- [Request routing](#request-routing)
- [Reading request data](#reading-request-data)
- [Returning responses](#returning-responses)
- [Configuration traits](#configuration-traits)
- [Managing state and structuring application](#managing-state-and-structuring-application)
- [Error handling](#error-handling)
- [Websockets](#websockets)
- [Cookies, session, and flash data](#cookies-session-and-flash-data)
- [TLS and mTLS](#tls-and-mtls)
- [Raw routes](#raw-routes)
- [Several applications on one server](#several-applications-on-one-server)
- [Interceptors](#interceptors)
- [Forms](#forms)
- [JSON](#json)
- [Static assets](#static-assets)
- [Debug mode and live reload](#debug-mode-and-live-reload)

### Basics


A keg application requires two things:
1. a set of routes, which are defined by annotating methods
2. a server, which is created from the routes and listens for incoming requests

```scala
// define routes by annotating methods
@keg.get("/hello")
def hello() =
  s"hello, world!"

@keg.post("/echo")
def echo(req: keg.Request) =
  req.text()

// use the keg.routes() macro to collect all annotated methods into a set of
// routes
val routes: Seq[keg.Route] = keg.routes()

// finally, create a server from the routes
val server: keg.Server = keg.Server(routes)

@main
def main() =
  // start the server to listen for incoming requests
  server.start()

  // not necessary, but this lets you gracefully shut down the server,
  // preventing new requests from being accepted and waiting for existing
  // requests to finish before exiting the application
  sys.addShutdownHook:
    server.stop()
    server.awaitTermination()
```


```
$ curl "http://localhost:8080/hello"
hello, world!
```

```
$ curl "http://localhost:8080/echo" -d "hello"
hello
```


By default the server listens on port 8080. You can change this by setting
the `listeners` parameter when creating the server.

```scala
val serverWithConfig = keg.Server(
  routes,
  listeners = Seq(
    keg.Listener.Tcp("::", 8081),
    keg.Listener.Tcp("::1", 8082), // you can even listen on multiple ports!
    keg.Listener.Unix(java.nio.file.Path.of("app.sock")), // or on a Unix domain socket
    keg.Listener.Tcp(port = 8443, tls = Some(keg.Tls.Files(keyPath, certPath))) // see the TLS example for more info on HTTPS
  )
)
```


### Request routing


#### Defining routes

A method annotated with `@keg.get` will be called when a GET request to the
specified path is made.

```scala
@keg.get("/hello")
def hello() = "Hello, world!"
```

```
$ curl "http://localhost:8080/hello"
Hello, world!
```

Keg has an annotation for each common HTTP method:

```scala
@keg.post("/post")
def post() = "This is a POST request"
@keg.put("/put")
def put() = "This is a PUT request"
@keg.delete("/delete")
def delete() = "This is a DELETE request"
```

```
$ curl "http://localhost:8080/post" -X POST
This is a POST request
```

```
$ curl "http://localhost:8080/put" -X PUT
This is a PUT request
```

```
$ curl "http://localhost:8080/delete" -X DELETE
This is a DELETE request
```

However, you can also use the more general `@keg.route` annotation to
specify the path and the requests it accepts directly

```scala
@keg.route(
  "/generic",
  accepts = Seq(keg.Accept.Method("GET"), keg.Accept.Method("POST"), keg.Accept.Method("custommethod"))
)
def foo2() = "bar"
```

```
$ curl "http://localhost:8080/generic" -X custommethod
bar
```

#### Path parameters

Paths can contain parameters, which are specified by prefixing a path segment
with `:`. The parameter value will be passed as an argument to the method,
and automatically converted to the appropriate type (e.g. Int, String, etc.).

```scala
@keg.get("/hello/:name")
def helloName(name: String) =
  s"Hello, $name!"
```

```
$ curl "http://localhost:8080/hello/alice"
Hello, alice!
```


```scala
@keg.get("/add/:x/:y")
def add(x: Int, y: Int) =
  s"$x + $y = ${x + y}"
```

```
$ curl "http://localhost:8080/add/3/4"
3 + 4 = 7
```
Invalid input will result in a 400 Bad Request response without us having to
write any error handling code in the method itself!

```
$ curl "http://localhost:8080/add/3/foo" -i
HTTP/1.1 400 Bad Request
...
Invalid integer in path
...
```

Creating custom types for path parameters is also easy. Just define an
instance of `keg.FromPath` for your type, and Keg will automatically use it
to parse path parameters of that type. For example, if we have a `UserId` type:

```scala
case class UserId(value: String)
// we can define a `keg.FromPath` instance for it like this:
object UserId:
  given keg.FromPath[UserId] with
    def fromPath(segment: String, ctx: Unit) =
      if segment.startsWith("abc") then
        Right(UserId(segment))
      else
        Left(keg.Response("User ID must start with 'abc'", 400))
// and then we can use `UserId` as a parameter type in our route:
@keg.get("/users/:id")
def getUser(id: UserId) =
  s"User ID: ${id.value}"
```

```
$ curl "http://localhost:8080/users/abc123"
User ID: abc123
```

```
$ curl "http://localhost:8080/users/xyz123" -i
HTTP/1.1 400 Bad Request
...
User ID must start with 'abc'
```

#### Wildcard parameters

You can also define wildcard parameters that match the rest of the path using
`*`. For example, the following route will match any path that starts with
`/files/`:

```scala
@keg.get("/files/*")
def files(req: keg.Request) =
  // accessing wildcard parameters requires using `keg.Request` instead of typed
  // method parameters; this will be discussed in more detail in the next
  // section
  s"Requested file: ${req.remainingPathSegments.mkString("/")}"
```

```
$ curl "http://localhost:8080/files/path/to/file.txt"
Requested file: path/to/file.txt
```

#### Overlapping routes

Keg uses a greedy trie-based router, which does lookups in linear time to
number of path segments. The router has the following characteristics:
- static paths are always preferred
- followed by dynamic paths
- in case no match is found, the closest wildcard is used

It is possible to have a static and dynamic route overlap, in which case the
static route will take precedence over the dynamic one. This allows you to
build applications with "vanity" URLs, for example a GitHub-style web
interface for user profiles:

```scala
@keg.get("/:username")
def userProfile(username: String) =
  s"User profile for ${username}"
@keg.get("/settings")
def settings() =
  "User settings"
@keg.get("/*")
def notfound() =
  "Not found"
```

```
$ curl "http://localhost:8080/alice"
User profile for alice
```

```
$ curl "http://localhost:8080/settings"
User settings
```

```
$ curl "http://localhost:8080/alice/foo"
Not found
```
If you use this pattern, it is up to you to ensure that no users can register
with a username that conflicts with one of your static routes (e.g.
"settings" in the example above).




### Reading request data


You can access the HTTP request by adding a parameter of type `keg.Request`
to the method:

```scala
@keg.post("/req")
def req(req: keg.Request) =
  s"Method: ${req.method}, Path: ${req.path}, Body: ${req.text()}"
```

```
$ curl "http://localhost:8080/req" -d "hello"
Method: POST, Path: /req, Body: hello
```

Reading the body like this is bounded by the server's limits (at most 100
KiB by default, see `config` of `keg.Server`). Pass `keg.BodyOptions` to
choose other limits for a request: a larger maximum size, a timeout, or a
minimum rate at which the client must send. The body need not be read, but
if you do open it you should also close it.

```scala
@keg.post("/upload")
def upload(req: keg.Request) =
  val in = req.body(keg.BodyOptions(maxSize = 10 * 1024 * 1024))
  try
    val n = in.transferTo(java.io.OutputStream.nullOutputStream())
    s"received $n bytes\n"
  finally in.close()
```

```
$ curl "http://localhost:8080/upload" -d "hello"
received 5 bytes
```

The `keg.Request` class gives you access to all parts of an HTTP request,
including headers, query parameters, etc. It's technically enough to
implement a route, but it's usually more convenient to work with
higher-level abstractions that do validation and parsing for you.

Keg has built-in support for parsing many common types, including:
- form data (url-encoded and multipart, including file uploads)
- JSON (using ujson)


```scala
@keg.post("/form")
def form(data: keg.FormData) =
  s"name: ${data.fields("name")}, age: ${data.fields("age")}\n"

@keg.post("/json")
def json(data: ujson.Obj) =
  data

@keg.post("/json-any")
def jsonAny(data: ujson.Value) =
  data
```




```
$ curl "http://localhost:8080/form" -d "name=alice&age=42"
name: alice, age: 42
```


```
$ curl "http://localhost:8080/json" -d "{\"name\": \"alice\", \"age\": 42}"
{"name":"alice","age":42}
```

Notice how invalid input results in a 400 Bad Request response without us
having to write any error handling code in the method itself!

```
$ curl "http://localhost:8080/json" -d "[1, 2, 3]" -i
HTTP/1.1 400 Bad Request
...
Expected JSON object
```

```
$ curl "http://localhost:8080/json" -d "{\"name\": " -i
HTTP/1.1 400 Bad Request
...
Invalid JSON: exhausted input
```


```
$ curl "http://localhost:8080/json-any" -d "[1, 2, 3]"
[1,2,3]
```


### Returning responses


Keg will automatically serialize the return value of your route to the
appropriate content type based on its type. For example, a String will be
returned as text, a ujson.Obj will be returned as JSON, and an Array[Byte]
will be returned as binary.

```scala
@keg.get("/text")
def text() =
  "hello world"
```

```
$ curl "http://localhost:8080/text" -i
...
Content-Type: text/plain; charset=UTF-8
...
hello world
```



```scala
@keg.get("/json")
def json() =
  ujson.Obj("name" -> "alice", "age" -> 42)
```

```
$ curl "http://localhost:8080/json" -i
...
Content-Type: application/json; charset=UTF-8
...
{"name":"alice","age":42}
```


```scala
@keg.get("/binary")
def binary() =
  Array[Byte](1, 2, 3, 4, 5)
```

```
$ curl "http://localhost:8080/binary" -i
...
Content-Type: application/octet-stream
...
```

You can also return a `keg.Response` directly if you want more control over
the response, such as setting custom headers or status codes. For example,
the following route returns a JSON object with a custom status code and
header:


```scala
// override content type
@keg.get("/custom")
def custom() =
  keg.Response(
    ujson.Obj("name" -> "alice", "age" -> 42),
    status = 299,
    headers = Seq("X-Custom-Header" -> "Hello")
  )
```

```
$ curl "http://localhost:8080/custom" -i
HTTP/1.1 299
...
X-Custom-Header: Hello
...
{"name":"alice","age":42}
```

Keg integrates with the [geny](https://github.com/com-lihaoyi/geny)
ecosystem, so you can return any geny.Writable as a response body, and Keg
will stream it to the client.
For example, using scalatags! (note that keg itself does not depend on scalatags)

```scala
@keg.get("/html")
def index() =
  import scalatags.Text.all as h
  import h.given
  import scalatags.Text.tags2.title

  h.doctype("html")(
    h.html(
      h.head(
        title("Hello")
      ),
      h.body(
        h.h1("Hello, world!")
      )
    )
  )
```

```
$ curl "http://localhost:8080/html" -i
...
Content-Type: text/html
...
<!DOCTYPE html><html><head><title>Hello</title></head><body><h1>Hello, world!</h1></body></html>
```

You can also define your own custom response types by implementing the
`keg.ToResponse` trait for your type. For example, if we have a `HashedBlob` type:

```scala
case class HashedBlob(content: String)
// we can define a `keg.ToResponse` instance for it like this:
object HashedBlob:
  given keg.default.ToResponse[HashedBlob] with
    def toResponse(blob: HashedBlob, ctx: keg.default.Context) =
      keg.Response(
        ujson.Obj("content" -> blob.content),
        headers = Seq("X-Hash" -> blob.content.hashCode.toString)
      )
// and then we can return `HashedBlob` directly from our route:
@keg.get("/blob")
def hashedBlob() =
  HashedBlob("alice")
```

```
$ curl "http://localhost:8080/blob" -i
HTTP/1.1 200 OK
...
X-Hash: 92903040
...
{"content":"alice"}
```

#### Aborting with an error response

If you want to return an error response from your route, you have two
options:

- either build a regular `keg.Response` with the desired status code and body
  and return it directly, or
- call `keg.abort` with the desired status code and message

The former puts you in control of the entire response, while the latter
stops the route right away, from anywhere in its code, and leaves the
rendering of the error to the server (see the Error handling section).

```scala
@keg.get("/check/:x")
def abort(x: Int) =
  if x < 0 then
    keg.abort(400, "x must be non-negative")
  else
    s"x is $x"
```

```
$ curl "http://localhost:8080/check/5"
x is 5
```

```
$ curl "http://localhost:8080/check/-1" -i
HTTP/1.1 400 Bad Request
...
```




### Configuration traits


By default, keg's `FromRequest` and `ToResponse` type class instances are
defined as `given`s in companion objects. This works well for types you own,
but falls apart for external types (from third-party libraries or the
standard library) whose companion objects you cannot modify.

The *configuration traits* pattern solves this by collecting all instances
in a single object that extends `keg.derivation.Api`. Because `FromRequest`
is path-dependent on that object, instances defined inside it are scoped to
it and do not require touching the types' companion objects.

Routes are then annotated with `@app.get` / `@app.post` (instead of the
global `@keg.get` / `@keg.post`) so the macro looks up `FromRequest`
instances in the right scope.

#### Example

Suppose `Pagination` comes from an external library. We cannot add a
`given FromRequest[Pagination]` to its companion object, so we define it inside
our own `app` object instead. All other givens for external types go there
too, giving us one central place to look.

```scala
case class Pagination(page: Int, pageSize: Int) // imagine this is from a third-party library

object app extends keg.Api:

  // Defined here rather than in Pagination's companion object, which we don't control
  given FromRequest[Pagination] with
    def fromRequest(req: keg.Request, ctx: Context): Either[Reply, Pagination] =
      val page = req.params.get("page").flatMap(_.toIntOption).getOrElse(1)
      val pageSize = req.params.get("pageSize").flatMap(_.toIntOption).getOrElse(10)
      Right(Pagination(page, pageSize))

// Use `@app.post`, not `@keg.post`, so the macro resolves `FromRequest` inside `app`
@app.post("/profile")
def profile(pagination: Pagination) =
  s"Page: ${pagination.page}, Page Size: ${pagination.pageSize}\n"
```

```
$ curl "http://localhost:8080/profile?page=2&pageSize=5" -X POST
Page: 2, Page Size: 5
```

#### A context

A config trait can also build a *context* for each request. It is computed
once, in `wrap`, before any parameter is extracted, and passed to all the
trait's `FromRequest`s. This is the place for work that several parameters
depend on, such as looking up the session of a request: the parameters then
read what they need from the context instead of each repeating the lookup.
(`wrap` runs around each route of the trait: `next` extracts the
parameters, calls the route, and converts its return value.)

`keg.Api` has no context (it is `Unit`), so a trait with a context mixes in
the standard traits itself: `StandardFroms` for the built-in parameter
types, and `RawReplies` for the built-in return types.

```scala
case class Session(user: Option[String], lang: String)

case class User(name: String)
case class Lang(code: String)

object web
    extends keg.derivation.BaseApi
    with keg.derivation.StandardFroms
    with keg.derivation.RawReplies:
  type Context = Session

  // stands in for a session store, e.g. a database
  val sessions = Map("s3cr3t" -> "alice")

  // once per request
  def wrap(req: keg.Request, next: Context => Reply) =
    val user = req.headers.get("x-session").flatMap(sessions.get)
    val lang = req.headers.get("accept-language").map(_.take(2)).getOrElse("en")
    next(Session(user, lang))

  // read from the context, for every parameter that needs them
  given FromRequest[User] with
    def fromRequest(req: keg.Request, ctx: Context): Either[Reply, User] =
      ctx.user match
        case Some(name) => Right(User(name))
        case None       => Left(keg.Response("Not logged in", 401))

  given FromRequest[Lang] with
    def fromRequest(req: keg.Request, ctx: Context): Either[Reply, Lang] =
      Right(Lang(ctx.lang))

@web.get("/greeting")
def greeting(user: User, lang: Lang) = lang.code match
  case "fr" => s"Bonjour ${user.name} !\n"
  case _    => s"Hello ${user.name}!\n"
```

```
$ curl "http://localhost:8080/greeting" -H "X-Session: s3cr3t" -H "Accept-Language: fr-CH"
Bonjour alice !
```

```
$ curl "http://localhost:8080/greeting" -i
HTTP/1.1 401 Unauthorized
...
Not logged in
```

#### A reply type

So far, routes returned values that keg knows how to turn into a
response, such as strings, through `ToResponse` instances. These instances
come from `RawReplies`, and each produces a response on its own.

Sometimes all responses of a part of your application should have something
in common: a JSON API whose responses all use the same envelope, or HTML
pages which all share the same layout. A config trait can then define its
own *reply type*: what its routes produce, before `wrap` turns it into a
response. The trait's `ToResponse` instances produce a reply, and `wrap`
renders every reply, in one place.

Here, each reply of an API is a status and a JSON payload, which `wrap` puts
in an envelope: `{"data": ...}` for a success, and `{"error": ...}` for an
error. The trait leaves out `RawReplies`, so its routes can only return
what its own instances accept, and no response escapes the envelope.

```scala
case class ApiReply(status: Int, payload: ujson.Value)

object jsonApi extends keg.derivation.BaseApi with keg.derivation.StandardFroms:
  type Context = Unit
  type Reply = ApiReply

  // any value with a JSON writer is a successful reply
  given [A: upickle.default.Writer]: ToResponse[A] with
    def toResponse(value: A, ctx: Context) =
      ApiReply(200, ujson.Obj("data" -> upickle.default.writeJs(value)))

  // every reply is rendered here, errors included
  def wrap(req: keg.Request, next: Context => Reply) =
    val reply =
      try next(())
      catch case e: keg.HttpException =>
        ApiReply(e.code, ujson.Obj("error" -> e.message))
    keg.Response[keg.Data](reply.payload, reply.status)

case class Book(title: String, author: String) derives upickle.default.Writer

val books = Map(1 -> Book("Dune", "Frank Herbert"))

@jsonApi.get("/books/:id")
def book(id: Int): Book =
  books.getOrElse(id, keg.abort(404, "No such book"))
```

```
$ curl "http://localhost:8080/books/1"
{"data":{"title":"Dune","author":"Frank Herbert"}}
```

```
$ curl "http://localhost:8080/books/2" -i
HTTP/1.1 404 Not Found
...
{"error":"No such book"}
```

```
$ curl "http://localhost:8080/books/abc"
{"error":"Invalid integer in path"}
```

Since the trait has no `ToResponse` for anything else, a route returning
something else doesn't compile. For example, a plain `keg.Response` would
bypass the envelope, so it is rejected:

```scala
// @jsonApi.get("/books/:id/raw")
// def rawBook(id: Int) = keg.Response("Dune by Frank Herbert")
//
// error: No given instance of ToResponse[keg.model.Response[java.lang.String]]
// found for method 'rawBook'
```


```scala
val routes = keg.routes()

@main
def main() =
  val server = keg.Server(routes)
  server.start()

  sys.addShutdownHook:
    server.stop()
    server.awaitTermination()
```


### Managing state and structuring application


State management and dependency injection is often a key part of web
frameworks that is prone to scope creep.

Keg takes on a very limited role in state management: essentially, it only
focuses on mechanisms to inject request-scoped state. Application state is
not managed by keg, and users are free to use whatever they wish, be it plain
classes with parameters or anything else.

The recommended way to inject request-scoped state is by using the
configuration-trait pattern described earlier, but where the configuration
trait contains state.

For example, a typical use case is requiring a logged-in user: the
`FromRequest[User]` instance looks up the session and either yields the user
or short-circuits the request with a `401 Unauthorized` — similar to [request
guards in Rocket](https://rocket.rs/guide/v0.5/requests/#request-guards).


```scala
case class User(name: String)

object app extends keg.Api:
  // in a real application, this would likely be a database or an external service
  val userDb = collection.mutable.Map[String, User]("alice" -> User("Alice"))

  given FromRequest[User] with
    def fromRequest(req: keg.Request, ctx: Context): Either[Reply, User] =
      userDb.get(req.params.get("username").getOrElse("")) match
        case Some(user) => Right(user)
        case None       => Left(keg.Response("Unauthorized\n", 401))

@app.post("/profile")
def profile(user: User) =
  s"Hello, ${user.name}!\n"

val routes = keg.routes()

@main
def main() =
  val server = keg.Server(routes)
  server.start()
```

```
$ curl "http://localhost:8080/profile?username=alice" -X POST
Hello, Alice!
```

```
$ curl "http://localhost:8080/profile?username=nobody" -X POST -i
HTTP/1.1 401 Unauthorized
...
Unauthorized
```

Note that you are not limited to static objects! You can make your whole
application as modular as you like, using plain classes for dependency
injection.

```scala
class UserService:
  val userDb = collection.mutable.Map[String, User]("alice" -> User("Alice"))

class App(userService: UserService) extends keg.Api:
  given FromRequest[User] with
    def fromRequest(req: keg.Request, ctx: Context): Either[Reply, User] =
      userService.userDb.get(req.params.get("username").getOrElse("")) match
        case Some(user) => Right(user)
        case None       => Left(keg.Response("Unauthorized\n", 401))

class Routes(app: App):

  @app.post("/profile")
  def profile(user: User) =
    s"Hello, ${user.name}!\n"

  val routes = keg.routes()

def main2() =
  val userService = UserService()
  val app = App(userService)
  val routes = Routes(app).routes
  val server = keg.Server(routes)
  server.start()
```


### Error handling


Sooner or later, something goes wrong while handling a request: the client
asks for a user that doesn't exist, sends a malformed parameter, or your
code has a bug. Keg offers several ways to deal with errors, from the
simplest to the most specific. Start with the first, and move on to the next
ones when you need more control.

#### Returning an error response

An HTTP response carries a status code, which tells the client whether its
request succeeded. The simplest way to report an error is to return a
response with the appropriate code yourself:

```scala
val users = Map(1 -> "alice", 2 -> "bob")

@keg.get("/users/:id")
def user(id: Int) =
  users.get(id) match
    case Some(name) => keg.Response(s"Hello, $name!\n")
    case None       => keg.Response("No such user\n", 404)
```

```
$ curl "http://localhost:8080/users/3" -i
HTTP/1.1 404 Not Found
...
No such user
```

#### Aborting

Returning a response works well when the error is the only thing the
route has to decide. But often, the error turns up halfway through the
route's code, or deep down in a helper function. Instead of passing it
back up, you can *abort* the request with `keg.abort`, from anywhere:

```scala
def findUser(id: Int): String =
  users.getOrElse(id, keg.abort(404, "No such user"))

@keg.get("/greet/:id")
def greet(id: Int) =
  val name = findUser(id)
  s"Hello, $name!\n"
```

```
$ curl "http://localhost:8080/greet/3" -i
HTTP/1.1 404 Not Found
...
```

`keg.abort` throws a `keg.HttpException`, which carries the status code and
a message for the client. By default, keg answers with the message (or, if
you leave it out, with the code's standard description, such as "Not
Found").

Keg itself reports errors the same way. For example, when a request's path
matches no route, keg answers with a 404, and when a parameter is invalid,
such as `abc` for the `id: Int` above, keg answers with a 400 and a message
saying what's wrong.

#### A custom error handler

To change how errors look, give the server an *error handler*: a function
that receives the request and the error, and returns the response to send.
It handles all errors of the server, whether they come from `keg.abort`, from
keg itself, or from a bug in your code.

A bug shows up as an exception other than `keg.HttpException`. Its message
is not meant for the client, and could reveal details about your server,
such as file paths or database queries, so it should never be part of the
response. Keg's default handler logs it and answers "Internal Server Error".

```scala
def handleError(req: keg.Request, error: Throwable): keg.RawResponse =
  error match
    // an error meant for the client
    case e: keg.HttpException =>
      keg.Response(s"Sorry, that didn't work: ${e.message}\n", e.code)

    // a bug: log it, and keep the details to ourselves
    case e =>
      scribe.error(s"error handling ${req.method} ${req.path}", e)
      keg.Response("Something went wrong on our side, sorry!\n", 500)

@keg.get("/fail")
def broken(): String =
  throw new RuntimeException("something went wrong")
```

```
$ curl "http://localhost:8080/doesnotexist" -i
HTTP/1.1 404 Not Found
...
Sorry, that didn't work: No route for /doesnotexist
```

```
$ curl "http://localhost:8080/fail" -i
HTTP/1.1 500 Internal Server Error
...
Something went wrong on our side, sorry!
```

The error handler is passed to the server when it is created (see `main`
below). Make sure it doesn't throw exceptions itself: there would be nothing
left to turn them into a response, and the client would see the connection
closed.

#### Errors of a configuration trait

An application often has parts that should report errors differently. For
example, a JSON API should answer with JSON errors, while the rest of the
site answers with HTML pages.

Remember that a configuration trait (see "Configuration traits" above)
decides how its routes are called. Its `wrap` method runs around each of
them, so it can catch their errors, before they reach the server's error
handler:

```scala
object api extends keg.Api:

  // builds the error responses of this API
  def fail(code: Int, message: String): keg.Response[keg.Data] =
    keg.Response(ujson.Obj("error" -> message), code)

  override def wrap(req: keg.Request, next: Context => Reply) =
    try next(())
    catch case e: keg.HttpException => fail(e.code, e.message)

@api.get("/api/users/:id")
def apiUser(id: Int) =
  ujson.Obj("name" -> findUser(id))
```

```
$ curl "http://localhost:8080/api/users/3"
{"error":"No such user"}
```

```
$ curl "http://localhost:8080/api/users/abc"
{"error":"Invalid integer in path"}
```

A trait's own parameter types can reject a request too. Their `fromRequest`
returns either the parameter's value (`Right`) or the response to send
instead (`Left`). With a helper like `fail` above, these rejections look like
the trait's other errors:

```scala
case class ApiKey(key: String)

given api.FromRequest[ApiKey] with
  def fromRequest(req: keg.Request, ctx: api.Context) =
    req.headers.get("x-api-key") match
      case Some(key) => Right(ApiKey(key))
      case None      => Left(api.fail(401, "Missing API key"))

@api.get("/api/secret")
def secret(key: ApiKey) =
  ujson.Obj("secret" -> 42)
```

```
$ curl "http://localhost:8080/api/secret" -i
HTTP/1.1 401 Unauthorized
...
{"error":"Missing API key"}
```


```scala
val routes = keg.routes()

@main
def main() =
  val server = keg.Server(routes, handleError = handleError)
  server.start()
```


### Websockets


A websocket handler is a plain function from a `keg.WsConnection` to `Unit`.
It runs on its own virtual thread, using blocking calls to `receive()` and
`send()`. Blocking gives you backpressure in both directions: a slow peer
slows down `send()`, and keg stops reading from the network while the handler
is not calling `receive()`.

The handler owns the connection: when it returns, the connection is closed
(with code 1011 if it threw). `receive()` returns `Ws.Closed` as its last
event, however the connection ended.


```scala
@keg.websocket("/hello/:x")
def hello(x: String): keg.RawResponse =
  if x != "secret" then
    // you can also return a normal HTTP response in a websocket handler if you
    // want to
    keg.Response("Unauthorized", status = 401)
  else
    // The handler runs on its own virtual thread once the connection is
    // established. It owns the connection, which is closed when it returns.
    keg.WsResponse: conn =>
      conn.send(keg.Ws.Text("hello world"))

      var open = true
      while open do
        // receive() blocks until the next message arrives
        conn.receive() match
          case keg.Ws.Text(txt) =>
            // send() blocks while the send queue is full
            conn.send(keg.Ws.Text(s"echo: $txt"))
          case keg.Ws.Binary(data) =>
            conn.send(keg.Ws.Binary(data))
          case keg.Ws.Closed(status) =>
            // the last event, however the connection ended
            println(s"Connection closed: ${status.code} ${status.reason}")
            open = false
```

`send()`, `close()`, `abort()` and `awaitClose()` may be called from any
thread, for example to push server-side events to the client while the
handler thread is waiting in `receive()`. `close()` never blocks: it sends
the queued messages and a Close frame in the background, and if the peer
does not complete the close handshake within a timeout, the connection is
dropped. `abort()` drops it at once, and `awaitClose()` waits until the
connection has ended and tells you how.

Keg answers pings, and sends keepalive pings itself to detect and drop
connections to peers that stop responding. The timeouts can be set per
route with `keg.WsResponse(handler, keg.Ws.Settings(...))`.

The following examples show common patterns. Each one is a complete
application with tests in the `examples` directory.




#### Broadcasting to many clients


A chat server: every message a client sends is broadcast to everyone in the
same room.

The interesting part is slow clients. `send()` blocks while the peer is not
keeping up, so a broadcaster that called `send()` on every subscriber in turn
would be held up by the slowest one. Instead, each subscriber gets a bounded
outbox and its own writer thread. Broadcasting only puts the message into the
outboxes, which never blocks.

When an outbox is full, the subscriber is not keeping up and we have to pick
a policy. Here, the message is dropped for that subscriber. Other options are
to disconnect it with `ws.abort()`, or to block the broadcaster (which brings
back the problem we set out to avoid).

Each connection therefore has two threads: the handler thread reads from
the socket, and the writer thread writes to it.

Full source and tests: [examples/wsbroadcast](examples/wsbroadcast)



```scala
class Subscriber(ws: keg.WsConnection):
  private val outbox = ArrayBlockingQueue[String](64)
  val dropped = AtomicLong()

  /** Called by broadcasters. Never blocks. */
  def offer(message: String): Unit =
    if !outbox.offer(message) then dropped.incrementAndGet()

  /** Run by this subscriber's writer thread until it is interrupted or the
    * connection fails. */
  def writeLoop(): Unit =
    try
      while true do ws.send(keg.Ws.Text(outbox.take()))
    catch
      case _: InterruptedException => // the handler is done
      case _: java.io.IOException  => // the connection is closing or failed

class Room:
  private val subscribers = ConcurrentHashMap.newKeySet[Subscriber]()

  def join(s: Subscriber): Unit = subscribers.add(s)
  def leave(s: Subscriber): Unit = subscribers.remove(s)
  def broadcast(message: String): Unit = subscribers.forEach(_.offer(message))

  /** Total number of messages dropped for slow subscribers. */
  def dropped: Long =
    var n = 0L
    subscribers.forEach(s => n += s.dropped.get())
    n

// Rooms are created on demand and never removed, to keep the example short.
val rooms = ConcurrentHashMap[String, Room]()
def room(name: String): Room = rooms.computeIfAbsent(name, _ => Room())

@keg.websocket("/chat/:roomName/:user")
def chat(roomName: String, user: String): keg.WsResponse = keg.WsResponse: ws =>
  val r = room(roomName)
  val me = Subscriber(ws)
  val writer = Thread.ofVirtual().start(() => me.writeLoop())
  r.join(me)
  r.broadcast(s"* $user joined")

  // This thread is the reader.
  try
    var open = true
    while open do
      ws.receive() match
        case keg.Ws.Text(text) => r.broadcast(s"$user: $text")
        case keg.Ws.Binary(_)  => // not supported in this chat
        case keg.Ws.Closed(_)  => open = false
  finally
    r.leave(me)
    // Stop the writer before returning. Wherever it is blocked (waiting for
    // its outbox, or in send() waiting for room), the interrupt wakes it up.
    writer.interrupt()
    writer.join()
    r.broadcast(s"* $user left")

// Server-side code can broadcast too, for example from a regular HTTP route.
@keg.post("/chat/:roomName")
def announce(roomName: String, req: keg.Request): String =
  room(roomName).broadcast(s"* announcement: ${req.text()}")
  "ok\n"
```




#### Two threads on one connection


A stock ticker, where two threads share one connection. The client sends commands such as `subscribe AAPL` and `unsubscribe AAPL`.
Meanwhile, the server pushes prices for the current subscriptions every
100ms, independently of what the client sends.

- The handler thread reads commands with `receive()` and replies to them.
- A second thread pushes prices with `send()`.

Both threads call `send()`, which is safe. The set of subscriptions is
shared between them, so it is a concurrent set.

The part that is easy to get wrong is shutdown. When the client goes away,
the reader sees `Closed` and must stop the pusher, otherwise the pusher
thread would leak. The pusher may also notice first, when a `send()` fails;
it then just exits, and the reader stops when `Closed` arrives.

Full source and tests: [examples/wsticker](examples/wsticker)





```scala
@keg.websocket("/ticker")
def ticker(): keg.WsResponse = keg.WsResponse: ws =>
  val symbols = ConcurrentHashMap.newKeySet[String]()

  val pusher = Thread.ofVirtual().start: () =>
    Ticker.running.incrementAndGet()
    try
      var tick = 0L
      while true do
        symbols.forEach: symbol =>
          ws.send(keg.Ws.Text(f"$symbol ${Ticker.price(symbol, tick)}%.2f"))
        tick += 1
        Thread.sleep(100)
    catch
      case _: InterruptedException => // stopped by the reader
      case _: java.io.IOException  => // the connection is closing or failed
    finally
      Ticker.running.decrementAndGet()

  try
    var open = true
    while open do
      ws.receive() match
        case keg.Ws.Text(s"subscribe $symbol") =>
          symbols.add(symbol)
          ws.send(keg.Ws.Text(s"ok subscribe $symbol"))
        case keg.Ws.Text(s"unsubscribe $symbol") =>
          symbols.remove(symbol)
          ws.send(keg.Ws.Text(s"ok unsubscribe $symbol"))
        case keg.Ws.Text(other) =>
          ws.send(keg.Ws.Text(s"error unknown command: $other"))
        case keg.Ws.Binary(_) =>
          ws.send(keg.Ws.Text("error binary messages are not supported"))
        case keg.Ws.Closed(_) =>
          open = false
  finally
    pusher.interrupt()
    pusher.join()
```




#### Detecting dead connections


A client that disappears without closing its connection (a laptop going to
sleep, a dropped mobile connection, a proxy silently forgetting the
connection) would otherwise not be noticed for a long time: TCP only reports
an error once it tries to send something and gives up, which can take many
minutes. Until then, the handler would sit in `receive()`.

Keg therefore sends a ping to every connection at a regular interval.
Clients answer pings automatically (browsers do so without any JavaScript),
so a live client always sends something back. If nothing at all has been
received from a client for longer than a timeout, keg presumes it dead and
drops the connection. The handler then sees `Closed` with code 1006
(Abnormal), like for any other connection that ends without a close
handshake.

Both durations can be set per route with `keg.Ws.Settings`. Shorter
values detect dead clients sooner, at the cost of more traffic.

Full source and tests: [examples/wsheartbeat](examples/wsheartbeat)



```scala
class Echo(settings: keg.Ws.Settings):

  /** For tests: the number of open connections, and how the last one ended. */
  val connections = AtomicInteger()
  val lastStatus = AtomicReference[keg.Ws.CloseStatus]()

  @keg.websocket("/echo")
  def echo(): keg.WsResponse = keg.WsResponse(handle, settings)

  private def handle(conn: keg.WsConnection): Unit =
    connections.incrementAndGet()
    try
      var open = true
      while open do
        conn.receive() match
          case keg.Ws.Text(text)   => conn.send(keg.Ws.Text(text))
          case keg.Ws.Binary(data) => conn.send(keg.Ws.Binary(data))
          case keg.Ws.Closed(status) =>
            if status.code == keg.Ws.CloseStatus.Abnormal then
              println("Connection lost (no close handshake)")
            lastStatus.set(status)
            open = false
    finally connections.decrementAndGet()

  val routes = keg.routes()

val echo = Echo(keg.Ws.Settings(keepaliveInterval = 10.seconds, keepaliveTimeout = 30.seconds))
```




#### Request/response


Request/response (RPC) over a websocket. The client sends requests such as

```json
{"id": 1, "method": "add", "params": [1, 2]}
```

and the server answers each one with a response carrying the same id:

```json
{"id": 1, "result": 3}
```

Every request runs on its own virtual thread, so a slow request does not
hold up the ones behind it, and responses can arrive in a different order
than the requests were sent. That is what the ids are for.

The number of requests in flight per connection is limited by a semaphore.
When the limit is reached, the reader blocks before calling `receive()`
again, and keg stops reading from the network: a client that sends requests
faster than they can be handled is slowed down instead of piling up threads.

When the connection closes, requests that are still running are interrupted,
and the handler waits for them to finish before returning.

Full source and tests: [examples/wsrpc](examples/wsrpc)



```scala
def call(method: String, params: ujson.Value): ujson.Value = method match
  case "add"   => ujson.Num(params.arr.map(_.num).sum)
  case "upper" => ujson.Str(params.str.toUpperCase)
  case "sleep" => // a slow request
    Thread.sleep(params.num.toLong)
    params
  case other => throw IllegalArgumentException(s"unknown method: $other")

def handle(request: String): String =
  var id: ujson.Value = ujson.Null
  val response =
    try
      val req = ujson.read(request)
      id = req.obj.getOrElse("id", ujson.Null)
      val params = req.obj.getOrElse("params", ujson.Null)
      ujson.Obj("id" -> id, "result" -> call(req("method").str, params))
    catch case NonFatal(e) => ujson.Obj("id" -> id, "error" -> e.getMessage)
  ujson.write(response)

@keg.websocket("/rpc")
def rpc(): keg.WsResponse = keg.WsResponse: ws =>
  val executor = Executors.newVirtualThreadPerTaskExecutor()
  val slots = Semaphore(16)
  try
    var open = true
    while open do
      ws.receive() match
        case keg.Ws.Text(request) =>
          slots.acquire()
          try
            executor.execute: () =>
              try ws.send(keg.Ws.Text(handle(request)))
              catch
                case _: InterruptedException => // the connection closed
                case _: java.io.IOException  => // the connection is closing or failed
              finally slots.release()
          catch
            case e: Throwable =>
              slots.release() // the task was never scheduled
              throw e
        case keg.Ws.Binary(_) => ws.close(keg.Ws.CloseStatus.Unsupported, "text only")
        case keg.Ws.Closed(_) => open = false
  finally
    executor.shutdownNow() // interrupts requests that are still running...
    executor.close() // ...and waits for them to finish
```




#### Streaming progress


Streaming the progress of a long-running job.

The client opens a connection to start a job. The server sends a message
after every step, then the result, and then simply returns from the handler,
which closes the connection.

The handler never calls `receive()`, since the client has nothing to say
here. If the client disconnects early, the next `send()` fails with a
`ConnectionClosedException`, which ends the handler; keg only logs it at debug
level, since the connection is already gone.

Parameters are validated before the connection is upgraded, so a bad request
still gets a regular HTTP error response.

Full source and tests: [examples/wsprogress](examples/wsprogress)


```scala
@keg.websocket("/jobs/:steps")
def job(steps: Int): keg.RawResponse =
  if steps < 1 || steps > 100 then
    keg.Response("steps must be between 1 and 100\n", status = 400)
  else
    keg.WsResponse: ws =>
      var total = 0L
      for i <- 1 to steps do
        Thread.sleep(50) // pretend to do some work
        total += i
        ws.send(keg.Ws.Text(s"progress $i/$steps"))
      ws.send(keg.Ws.Text(s"done $total"))
```




### Cookies, session, and flash data



Cookies are an essential part of web development, allowing you to store data
on the client and have it sent back to the server. Keg has built-in support
for working with cookies.

```scala
@keg.get("/get")
def hello(req: keg.Request) =
  val savedData: Option[keg.Cookie] = req.cookies.get("data")
  savedData match
    case Some(cookie) =>
      s"hello again! you previously saved: ${cookie.value}\n"
    case None =>
      s"hello, nice to meet you! you haven't saved anything yet.\n"

@keg.post("/post")
def save(req: keg.Request) =
  val data = req.text()
  // set a cookie with the saved data; this will be sent back to the client in
  // the response, and the client will send it back in future requests
  keg.Response(
    s"saved: $data\n",
    cookies = Seq(keg.Cookie("data", data, path = "/"))
  )
```

```
$ curl "http://localhost:8080/get"
hello, nice to meet you! you haven't saved anything yet.
```

```
$ curl "http://localhost:8080/post" -d "my-secret-data" --cookie-jar /tmp/cookies.txt
saved: my-secret-data
```

```
$ curl "http://localhost:8080/get" --cookie /tmp/cookies.txt
hello again! you previously saved: my-secret-data
```

A common pattern is to use cookies to store session data on the client,
essentially long-lived data that is associated with a particular user.
Instead of wrangling raw cookies directly for this, Keg provides a convenient
`session` abstraction that allows you to store and access key-value pairs.

> [!NOTE]
>
> Session data is signed by the server, but not encrypted. This means that
> someone can't forge key-value pairs sent to the server, but they can read
> them if they have access to the cookie.

```scala
@keg.get("/session")
def session(req: keg.Request) =
  val data: Map[String, String] = req.session
  val userId = data.getOrElse("userId", "unknown")
  s"your user ID is: $userId\n"

@keg.post("/login")
def login(req: keg.Request) =
  // in a real application, you would verify the user's credentials and generate
  // a unique user ID; for this example, we'll just use a fixed user ID
  val userId = "user-123"
  // set the user ID in the session; this will be stored server-side and associated with the client via a session cookie
  keg.Response(
    s"logged in as user ID: $userId\n",
    session = Map("userId" -> userId)
  )
```

```
$ curl "http://localhost:8080/session"
your user ID is: unknown
```

```
$ curl "http://localhost:8080/login" -X POST --cookie-jar /tmp/cookies.txt
logged in as user ID: user-123
```

```
$ curl "http://localhost:8080/session" --cookie /tmp/cookies.txt
your user ID is: user-123
```

A flash is a special type of session data that is only available for the next
request; after that, it is automatically cleared. This is useful for storing
temporary messages that you want to show to the user after a redirect, as is
common in "classic" web applications. Keg has built-in support for flash
messages as well, which work similarly to sessions but are automatically
cleared after the next request.

```scala
@keg.get("/flash")
def flash(req: keg.Request) =
  val message: Option[String] = req.flash.get("message")
  message match
    case Some(msg) =>
      s"flash message: $msg\n"
    case None =>
      s"no flash message\n"

@keg.get("/set-flash")
def setFlash() =
  // set a flash message; this will be stored server-side and associated with
  // the client via a flash cookie, but it will only be available for the next
  // request; after that, it will be automatically cleared
  keg.Response(
    "flash message set\n",
    status = 302,
    flash = Map("message" -> "this is a flash message"),
    headers = Seq("location" -> "/flash") // typically you would set a flash message and then redirect the client to another page where the message will be displayed
  )
```

```
$ curl "http://localhost:8080/flash"
no flash message
```

```
$ curl "http://localhost:8080/set-flash" --cookie-jar /tmp/cookies.txt --cookie /tmp/cookies.txt --location
flash message: this is a flash message
```

```
$ curl "http://localhost:8080/flash" --cookie /tmp/cookies.txt
no flash message
```




### TLS and mTLS



Support for HTTPS is built in. You just need to provide a certificate and key
as standard PEM files, and give a listener TLS settings with `keg.Tls.Files`.
The certificate file can be followed by the intermediate certificates of its
chain (e.g. a `fullchain.pem`).

```scala
@keg.get("/hello")
def hello() =
  "hello world\n"

val server = keg.Server(
  keg.routes(),
  listeners = Seq(
    keg.Listener.Tcp(
      port = 8443,
      tls = Some(keg.Tls.Files(
        key = Path.of("creds/server.key"),
        cert = Path.of("creds/server.crt")
      ))
    )
  )
)
```

```
$ curl "https://localhost:8443/hello" --cacert creds/server-ca.crt
hello world
```
A server with certificates for several names can give several identities
(each a key and a certificate): the one for the name the client asks for
(SNI) is chosen, else the first.

```scala
keg.Tls.Files(Seq(
  keg.Tls.Identity(Path.of("a.key"), Path.of("a.crt")),
  keg.Tls.Identity(Path.of("b.key"), Path.of("b.crt"))
))
```

Changes to the files are picked up automatically, for new connections. This
means that if a certificate is updated (by an automated process for
example), the new certificate will be seamlessly used and no restart of the
server is required. If the new files are invalid, e.g. the key doesn't match
the certificate, the server keeps the previous ones and logs a warning.

It's also possible to use a client certificate for authentication. Add the
certificates of the authorities you trust for client certificates, and ask
clients for one with `clientAuth`:

```scala
val serverWithClientAuth = keg.Server(
  keg.routes(),
  listeners = Seq(
    keg.Listener.Tcp(
      port = 8443,
      tls = Some(keg.Tls.Files(
        key = Path.of("creds/server.key"),
        cert = Path.of("creds/server.crt"),
        clientCas = Seq(Path.of("creds/client-ca.crt")),
        clientAuth = keg.ClientAuth.Requested
      ))
    )
  )
)

// You can then access the client certificate in your routes.
@keg.get("/whoami")
def whoami(req: keg.Request) =
  req.clientCertificate match
    case Some(cert) => s"Your client certificate subject is: ${cert.subject}\n"
    case None => "No client certificate provided\n"
```

```
$ curl "https://localhost:8443/whoami" --cacert creds/server-ca.crt --cert creds/client.crt --key creds/client.key
Your client certificate subject is: CN=client
```

> [!IMPORTANT]
>
> **It is up to your application to check for the presence of a client
> certificate**: with `ClientAuth.Requested`, keg still accepts requests
> without a client certificate. It only guarantees that if
> `request.clientCertificate` is `Some(cert)` that it has been signed by one
> of the specified CAs and not expired. Use `ClientAuth.Required` to refuse
> clients without a certificate during the TLS handshake.



### Raw routes


Keg is structured as a layered framework. At the very top, you write your
application code by annotating methods with `@keg.get`, `@keg.post`, etc.
This is the most convenient way to write your application, but isn't what's
actually happening under the hood. Keg actually uses a different
representation for your routes. The annotations are just a thin layer that
generates the underlying data structures for you.

If you want more control, you can skip the annotations and write the
underlying data structures directly. This is more verbose, but can be useful
for quickly writing a simple server or advanced use cases, such as building
routes programmatically.


```scala
val routes = Seq(
  keg.Route(
    path = "/",
    accepts = Seq(keg.Accept.Method("GET")),
    invoke = _ =>
      keg.Response("Hello, World!", 200)
  ),
  keg.Route(
    path = "/echo",
    accepts = Seq(keg.Accept.Method("POST")),
    invoke = req =>
      val body = req.text()
      keg.Response(s"Echo: $body", 200)
  ),
  keg.Route(
    path = "/fail",
    invoke = _ =>
      throw RuntimeException("something went wrong")
  ),
  keg.Route(
    path = "/*",
    invoke = (req) =>
      keg.Response("Custom 404 Not Found", 404)
  )
)

val server = keg.Server(
  routes,
  handleError = (req, error) =>
    val code = error match
      case e: keg.HttpException => e.code
      case _ => 500
    keg.Response(s"Custom error page: $code", code)
)
```



### Several applications on one server


A `keg.Server(routes, ...)` serves one application. Under the hood, the
application is a `keg.Handler`: a function that answers requests, which the
server runs. A handler can also be called from another function, which
chooses per request which application answers. This way, several
applications share a server and its ports: for example several sites under
different domains, each with its own routes, secrets and error handling.


```scala
object shop:
  @keg.get("/")
  def index() = "Welcome to the shop\n"

  val handler = keg.Handler(keg.routes())

object blog:
  @keg.get("/")
  def index() = "Welcome to the blog\n"

  val handler = keg.Handler(keg.routes())

/** The host of a request, lowercased, without port or trailing dot. */
def host(req: keg.httpd.Request): Option[String] =
  req.headers().get("host").map: h =>
    val noPort =
      if h.startsWith("[") then h.takeWhile(_ != ']') + "]" // IPv6 literal
      else h.takeWhile(_ != ':')
    noPort.stripSuffix(".").toLowerCase

val server = new keg.Server(
  (req, res) =>
    host(req) match
      case Some("shop.example.com") => shop.handler(req, res)
      case Some("blog.example.com") => blog.handler(req, res)
      case _ =>
        res.status(421) // Misdirected Request: this server doesn't serve the host
        res.contentLength(0)
        res.body().close()
)
```

```
$ curl -s "http://localhost:8080/" -H "Host: shop.example.com"
Welcome to the shop
```

```
$ curl -s "http://localhost:8080/" -H "Host: blog.example.com"
Welcome to the blog
```

```
$ curl -s -o /dev/null -w "%{http_code}\n" "http://localhost:8080/" -H "Host: example.org"
421
```

With HTTPS, a listener can serve a certificate per site, chosen by the name
the client asks for (see `keg.Tls.Files`). The certificate is chosen per
connection, but the application per request, by the host: clients reuse a
connection for every host that its certificate covers.

Each application keeps its own settings: give each its own secrets, so that
one doesn't accept the session cookies of another. Each also checks its own
requests (CSRF, authentication): the host, and so the application, is
chosen by the client.

A handler doesn't need to be a keg application, any function `(req, res) =>
Unit` will do. For example, to serve gRPC alongside a keg application:

```scala
new keg.Server((req, res) =>
  if req.headers().get("content-type").exists(_.startsWith("application/grpc"))
  then grpc(req, res)
  else app(req, res)
)
```

A handler can also be run by a `keg.httpd.HttpServer` directly, for programs
that manage the server themselves.



### Interceptors


An *interceptor* is a component that sits between the server and your
route handlers. It is called for every request that matches a route,
and can:
- perform side effects before or after calling the handler, or once the
  response has been sent (e.g. logging)
- modify the request before passing it to the handler
- modify the response before returning it to the client
- short-circuit the request and return a response directly (e.g. auth checks)

Interceptors are a good fit for cross-cutting concerns that are *opaque* to
the route handlers — things they don't need to know about, such as
logging, metrics or compression. For concerns that the handler *does* need to
know about (e.g. the currently logged-in user), prefer a custom `FromRequest`
instance instead.

#### Logging

The simplest kind of interceptor just runs side effects around the handler.
Here we print a line for every request, once it is done.

The handler only *describes* the response: the server sends it after `next`
has returned. To see how a request really ended, and how long it took
including sending the response, register an action on the request's scope
with `onClose`. It runs once the response has been sent, or once handling the
request failed (e.g. the client went away), and is told which. (Use
`scope.defer` instead for cleanup that doesn't care how the request ended.)

```scala
object LoggingInterceptor extends keg.Interceptor:
  def intercept(
    request: keg.Request,
    route: keg.Route,
    next: keg.Request => keg.RawResponse
  ): keg.RawResponse =
    val start = System.nanoTime()
    request.scope.onClose: outcome =>
      val ms = (System.nanoTime() - start) / 1_000_000
      val result = outcome match
        case keg.Scope.Outcome.Completed(r: keg.Response[?]) => r.status.toString
        case keg.Scope.Outcome.Completed(_) => "websocket or exchange"
        case keg.Scope.Outcome.Failed(e) => s"failed: $e"
      println(s"${request.method} ${request.path}: $result in $ms ms")
    next(request)
```

#### Request/response modification

Interceptors can also transform the request before it reaches the handler, or
wrap the response on the way back out. The following interceptor adds
transparent gzip compression: it decompresses a gzip-encoded request body
(if present) and compresses the response body when the client signals that it
accepts gzip encoding.

```scala
import java.util.zip.{GZIPInputStream, GZIPOutputStream}

object GzipInterceptor extends keg.Interceptor:
  def intercept(
    request: keg.Request,
    route: keg.Route,
    next: keg.Request => keg.RawResponse
  ): keg.RawResponse =
    // Decompress request body if Content-Encoding: gzip. The server limits
    // what the client sends; the decompressed body must be limited here: a
    // small body could expand without bound.
    val req =
      if request.headers.get("content-encoding").exists(_.equalsIgnoreCase("gzip")) then
        request.copy(body = options =>
          val in = GZIPInputStream(request.body(options))
          options.maxSize match
            case max: Long => Bounded(in, max)
            case null => in
        )
      else
        request

    val response = next(req)

    // Compress response if client accepts gzip
    val clientAcceptsGzip = request.headers
      .getAll("accept-encoding")
      .flatMap(_.split(','))
      .map(_.trim.toLowerCase)
      .exists(_ == "gzip")

    if !clientAcceptsGzip then response
    else
      response match
        case resp: keg.Response[keg.model.Data] =>
          val originalData = resp.data
          val compressedData = new keg.model.Data:
            def write(out: java.io.OutputStream): Unit =
              val gz = GZIPOutputStream(out)
              originalData.write(gz)
              gz.finish()
            def headers: Seq[(String, String)] = originalData.headers
            def contentLength: Option[Long] = None
          resp.copy(
            data = compressedData,
            headers = resp.headers :+ ("Content-Encoding" -> "gzip")
          )
        case other => other // websockets, exchanges

/** Fails, with 413, once more than `max` bytes have been read. */
class Bounded(in: java.io.InputStream, max: Long) extends java.io.FilterInputStream(in):
  private var count = 0L
  private def counted(n: Int): Int =
    if n > 0 then count += n
    if count > max then throw keg.HttpException(413, s"Request body exceeds $max bytes")
    n
  override def read(): Int =
    val b = super.read()
    counted(if b >= 0 then 1 else 0)
    b
  override def read(buf: Array[Byte], off: Int, len: Int): Int =
    counted(super.read(buf, off, len))
```

#### Short-circuiting

An interceptor can also return a response *without* calling `next`, which
completely bypasses the handler. This is useful for things like access
control. The example below rejects any request that doesn't carry a specific
header:

```scala
case class ApiKeyInterceptor(validKey: String) extends keg.Interceptor:
  def intercept(
    request: keg.Request,
    route: keg.Route,
    next: keg.Request => keg.RawResponse
  ): keg.RawResponse =
    request.headers.get("x-api-key") match
      case Some(key) if key == validKey =>
        next(request)
      case _ =>
        keg.Response("Unauthorized", 401)
```

#### Using interceptors

Interceptors are passed to `keg.Server` via the `interceptors` parameter.
They are applied in order, so the first interceptor in the list is the
outermost one (it runs first on the way in and last on the way out).

```scala
@keg.get("/hello")
def hello(req: keg.Request) =
  s"hello, ${req.headers.getOrElse("x-name", "world")}!\n"

val routes = keg.routes()

@main
def main() =
  val server = keg.Server(
    routes,
    interceptors = Seq(
      LoggingInterceptor,
      GzipInterceptor,
      ApiKeyInterceptor("secret")
    )
  )
  server.start()
```

```
$ curl "http://localhost:8080/hello" -H "x-api-key: secret" -H "x-name: alice"
hello, alice!
```

```
$ curl "http://localhost:8080/hello" -i
HTTP/1.1 401 Unauthorized
...
Unauthorized
```

```
$ curl "http://localhost:8080/hello" --compressed -H "x-api-key: secret"
hello, world!
```


### Forms


Keg supports two kinds of form data:

- **URL-encoded** (`application/x-www-form-urlencoded`): the default for
  HTML forms without file inputs.
- **Multipart** (`multipart/form-data`): used when forms include file
  uploads.

#### URL-encoded forms

Use `keg.FormData` to read URL-encoded submissions. Fields are accessible
by name via `form.fields`. Field data is capped at 30 KB by default; larger
submissions are rejected with `413 Content Too Large`.

```scala
@keg.post("/greet")
def greet(form: keg.FormData) =
  val name = form.fields.getOrElse("name", "world")
  s"Hello, $name!\n"
```

```
$ curl http://localhost:8080/greet -d "name=Alice"
Hello, Alice!
```

#### Multipart forms and file uploads

Use `keg.UploadFormData` to handle `multipart/form-data` requests. Plain
fields are in `form.fields`; uploaded files are in `form.files`. Each file
entry carries the original filename and a `java.nio.file.Path` pointing to a
temporary copy on disk — keg deletes it once the request is done, after the
response has been sent. To keep an upload, move it while handling the
request.

The default limits are 30 KB for plain fields and 100 MB per uploaded file;
submissions that exceed these limits are rejected with `413 Content Too
Large`.

```scala
@keg.post("/upload")
def upload(form: keg.UploadFormData) =
  val label = form.fields.getOrElse("label", "file")
  val file = form.files("content")
  val bytes = java.nio.file.Files.readAllBytes(file.path)
  s"$label (${file.filename}): ${new String(bytes)}\n"
```

```
$ printf "hello keg" | curl http://localhost:8080/upload  -F "label=message" -F "content=@-;filename=note.txt"
message (note.txt): hello keg
```




### JSON


Keg integrates with [upickle](https://com-lihaoyi.github.io/upickle/) for
JSON support, covering both raw and typed access.

#### Raw JSON

Parameters of type `ujson.Value`, `ujson.Obj`, or `ujson.Arr` are parsed
from the request body automatically. You can return them directly as
responses — keg serializes them back to JSON and sets `Content-Type:
application/json`.

```scala
@keg.post("/echo")
def echo(body: ujson.Value) =
  body
```

```
$ curl http://localhost:8080/echo -d '{"name":"Alice","scores":[1,2,3]}'
{"name":"Alice","scores":[1,2,3]}
```

#### Typed JSON with `derives ReadWriter`

For typed access, derive `upickle.default.ReadWriter` on a case class. Keg
picks up the generated instances automatically — the case class can be used
as a route parameter (request parsing) and as a return type (response
serialization) with no additional boilerplate:

```scala
case class Item(name: String, count: Int) derives upickle.default.ReadWriter

@keg.post("/double")
def double(item: Item) =
  item.copy(count = item.count * 2)
```

```
$ curl http://localhost:8080/double -d '{"name":"apples","count":5}'
{"name":"apples","count":10}
```

Malformed or missing fields produce a `400 Bad Request` automatically:

```
$ curl http://localhost:8080/double -d 'not json' -i
HTTP/1.1 400 Bad Request
...
```




### Static assets


Static assets such as stylesheets, scripts, and images can be served with
the helpers in `keg.Static`. By default, they look up assets on the
classpath (e.g. files in a module's `resources` directory, which get bundled
into the application's jar). Pass `from = keg.Static.Filesystem` to look
them up on the filesystem instead. On Scala Native, classpath resources are
only available if they are embedded in the binary, so use the filesystem
there.

#### Single assets

`Static.file` serves one fixed asset. Its `Content-Type` is derived from
the file extension.

```scala
@keg.get("/")
def index(req: keg.Request) =
  keg.Static.file(req, "/assets/index.html")
```

```
$ curl http://localhost:8080/
<!DOCTYPE html>
<html>
<head><link rel="stylesheet" href="/static/main.css"></head>
<body><h1>Hello, static world!</h1></body>
</html>
```

#### Directories

`Static.directory` serves assets from a directory, using the part of the
request path matched by a wildcard route. Here, a request to
`/static/main.css` serves the classpath resource `/assets/main.css`:

```scala
@keg.get("/static/*")
def assets(req: keg.Request) =
  keg.Static.directory(req, "/assets")
```

```
$ curl http://localhost:8080/static/main.css
h1 { color: teal; }
```

To serve files from the filesystem instead, pass `from =
keg.Static.Filesystem` (to `file` as well as to `directory`). Relative paths
are resolved against the server's working directory:

```scala
@keg.get("/files/*")
def files(req: keg.Request) =
  keg.Static.directory(req, "public", from = keg.Static.Filesystem)
```

```
$ curl http://localhost:8080/files/hello.txt
hello from the filesystem
```

Request paths containing `.` or `..` segments are rejected, so it's safe to
serve user-provided paths this way:

```
$ curl -i --path-as-is http://localhost:8080/files/../src/App.scala
HTTP/1.1 404 Not Found
...
```

#### Precompressed assets

If the client accepts a compressed encoding and a precompressed variant of an
asset exists next to it (e.g. `main.css.gz`), `Static` serves that
variant instead, with the appropriate `Content-Encoding` header. By default,
`br` and `gzip` are negotiated, in that order.

```
$ curl -s -o /dev/null -D - -H 'Accept-Encoding: gzip' http://localhost:8080/static/main.css | grep -i content-encoding
content-encoding: gzip
```




### Debug mode and live reload

Keg has a built-in debug mode that activates extra developer tooling. It is
enabled automatically when either the `KEG_DEBUG` or `DEBUG` environment
variable is set, or by passing `debugMode = true` to `keg.Server`:

```scala
val server = keg.Server(keg.routes(), debugMode = true)
```

In debug mode, keg changes the following behaviour:

- A persistent session secret is used across restarts, so session and flash
  cookies remain valid while developing.
- A live-reload script is injected into every HTML response. It connects back
  to the server and automatically reloads the page when the server restarts or
  when `keg.Reloader.reload()` is called — useful when wiring up a file-watcher
  or build-tool integration.

## Internals

### Layers

Keg is built as a layered framework:

- the high-level annotation-based code is in package `derivation`
- the routing logic and HTTP request/response modeling are in `main` and `model`;
  `main` runs them on keg's HTTP server, keg-httpd

Commonly used definitions are exported as top level definitions in the `keg.*`
package, this way a user can write `keg.Request` instead of `keg.model.Request`.

Package dependencies:

```mermaid
graph LR
  derivation
  model
  main
  util

  derivation --> model
  main --> model
```

Derivation and model layers are to be considered as library layers, no logging
or side-effecting is allowed; those are reserved for main.

### Response types

```mermaid
graph BT
  simple["Response[A]"]
  raw["Response[Data]"]
  ws["WsResponse"]
  web["RawResponse"]

  ws --> web
  raw --> web
  simple -.-> raw
```

The HTTP layer understands two types of responses:

  - "simple" HTTP responses (`Response[Data]`): these represent plain HTTP
    responses with streamable bodies.
  - web sockets (`WsResponse`)

These are abstracted by a type alias `RawResponse`, which is what a route
must return at the end of the day.

Even though a simple route will always need to return a `Response[Data]`,
where `Data` encodes something streamable, the response type is completely
generic `class Response[A]`. The reason for this is ergonomics:

  - in the derivation layer, we allow a user to return any type `T` from a
    method, so long as there is a `ToResponse[T]` available
  - we do this for two reasons:
    - out of symmetry to `FromRequest[?]`
    - to allow users to define common serialization logic in their config traits
  - assuming that a method can return an arbitrary `T`, it would be strange and
    counter-intuitive if it couldn't return a `Response[T]`. Essentially, we're
    saying that if serialization logic can be defined in the config trait, that
    same logic should apply for the case where a user returns that type wrapped
    in a response. Put another way, we say that a response can be a specialized
    return value.
  - for the conversion to work, the `routes()` macro uses the fact that
    `ToResponse`s are path-dependent
  - however, in the annotated method themselves, there is no `ToResponse`
    available (at least not without an import, which we want to avoid)
  - hence, we allow the *construction* of generic `Response[A]`s, but require
    that they be convertible via a `ToResponse` to a raw response

It would be *possible* to create a duplicate hierarchy, where `Response[Data]`
becomes an entirely different type which is used by the routing layer, and the
generic response is confined to the derivation layer

### RFCs

Check out docs/rfcs/ for some RFC-style documents. These range from
informational to suggesting new designs.

## Acknowledgements

Given the name "Keg" is a nod to "Cask", there is no surprise that it resembles
the latter. Keg started out as a heavily customized version of cask. [See
here](./docs/rfcs/0001-cask-diff.md) for a description of most changes and their
rationales.

## Notice about AI

Parts of this project have been developed with the assistance of LLMs. The
emphasis is on *assistance* however. This is not a "vibe coded" project. LLMs
have been mostly used to generate tests and examples, and in some cases (such as
parsers) working code from a specification.