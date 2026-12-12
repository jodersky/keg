package app

// By default, keg's `FromRequest` and `ToResponse` type class instances are
// defined as `given`s in companion objects. This works well for types you own,
// but falls apart for external types (from third-party libraries or the
// standard library) whose companion objects you cannot modify.
//
// The *configuration traits* pattern solves this by collecting all instances
// in a single object that extends `keg.derivation.Api`. Because `FromRequest`
// is path-dependent on that object, instances defined inside it are scoped to
// it and do not require touching the types' companion objects.
//
// Endpoints are then annotated with `@app.get` / `@app.post` (instead of the
// global `@keg.get` / `@keg.post`) so the macro looks up `FromRequest`
// instances in the right scope.

// #### Example
//
// Suppose `Pagination` comes from an external library. We cannot add a
// `given FromRequest[Pagination]` to its companion object, so we define it inside
// our own `app` object instead. All other givens for external types go there
// too, giving us one central place to look.
//snippet:start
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
//snippet:end
/* usage snippet
$ curl "http://localhost:8080/profile?page=2&pageSize=5" -X POST
Page: 2, Page Size: 5
*/

// #### A context
//
// A config trait can also build a *context* for each request. It is computed
// once, in `wrap`, before any parameter is extracted, and passed to all the
// trait's `FromRequest`s. This is the place for work that several parameters
// depend on, such as looking up the session of a request: the parameters then
// read what they need from the context instead of each repeating the lookup.
// (`wrap` runs around each endpoint of the trait: `next` extracts the
// parameters, calls the endpoint, and converts its return value.)
//
// `keg.Api` has no context (it is `Unit`), so a trait with a context mixes in
// the standard traits itself: `StandardFroms` for the built-in parameter
// types, and `RawReplies` for the built-in return types.
//snippet:start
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
//snippet:end
/* usage snippet
$ curl "http://localhost:8080/greeting" -H "X-Session: s3cr3t" -H "Accept-Language: fr-CH"
Bonjour alice !
*/
/* usage snippet
$ curl "http://localhost:8080/greeting" -i
HTTP/1.1 401 Unauthorized
...
Not logged in
*/

// #### A reply type
//
// So far, endpoints returned values that keg knows how to turn into a
// response, such as strings, through `ToResponse` instances. These instances
// come from `RawReplies`, and each produces a response on its own.
//
// Sometimes all responses of a part of your application should have something
// in common: a JSON API whose responses all use the same envelope, or HTML
// pages which all share the same layout. A config trait can then define its
// own *reply type*: what its endpoints produce, before `wrap` turns it into a
// response. The trait's `ToResponse` instances produce a reply, and `wrap`
// renders every reply, in one place.
//
// Here, each reply of an API is a status and a JSON payload, which `wrap` puts
// in an envelope: `{"data": ...}` for a success, and `{"error": ...}` for an
// error. The trait leaves out `RawReplies`, so its endpoints can only return
// what its own instances accept, and no response escapes the envelope.
//snippet:start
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
//snippet:end
/* usage snippet
$ curl "http://localhost:8080/books/1"
{"data":{"title":"Dune","author":"Frank Herbert"}}
*/
/* usage snippet
$ curl "http://localhost:8080/books/2" -i
HTTP/1.1 404 Not Found
...
{"error":"No such book"}
*/
/* usage snippet
$ curl "http://localhost:8080/books/abc"
{"error":"Invalid integer in path"}
*/

// Since the trait has no `ToResponse` for anything else, an endpoint returning
// something else doesn't compile. For example, a plain `keg.Response` would
// bypass the envelope, so it is rejected:
//snippet:start
// @jsonApi.get("/books/:id/raw")
// def rawBook(id: Int) = keg.Response("Dune by Frank Herbert")
//
// error: No given instance of ToResponse[keg.model.Response[java.lang.String]]
// found for method 'rawBook'
//snippet:end

//snippet:start
val routes = keg.routes()

@main
def main() =
  val server = keg.Server(routes)
  server.start()

  sys.addShutdownHook:
    server.stop()
    server.awaitTermination()
//snippet:end
