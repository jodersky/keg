package app

// Sooner or later, something goes wrong while handling a request: the client
// asks for a user that doesn't exist, sends a malformed parameter, or your
// code has a bug. Keg offers several ways to deal with errors, from the
// simplest to the most specific. Start with the first, and move on to the next
// ones when you need more control.
//
// #### Returning an error response
//
// An HTTP response carries a status code, which tells the client whether its
// request succeeded. The simplest way to report an error is to return a
// response with the appropriate code yourself:
//snippet:start
val users = Map(1 -> "alice", 2 -> "bob")

@keg.get("/users/:id")
def user(id: Int) =
  users.get(id) match
    case Some(name) => keg.Response(s"Hello, $name!\n")
    case None       => keg.Response("No such user\n", 404)
//snippet:end
/* usage snippet
$ curl "http://localhost:8080/users/3" -i
HTTP/1.1 404 Not Found
...
No such user
*/

// #### Aborting
//
// Returning a response works well when the error is the only thing the
// endpoint has to decide. But often, the error turns up halfway through the
// endpoint's code, or deep down in a helper function. Instead of passing it
// back up, you can *abort* the request with `keg.abort`, from anywhere:
//snippet:start
def findUser(id: Int): String =
  users.getOrElse(id, keg.abort(404, "No such user"))

@keg.get("/greet/:id")
def greet(id: Int) =
  val name = findUser(id)
  s"Hello, $name!\n"
//snippet:end
/* usage snippet
$ curl "http://localhost:8080/greet/3" -i
HTTP/1.1 404 Not Found
...
*/

// `keg.abort` throws a `keg.HttpException`, which carries the status code and
// a message for the client. By default, keg answers with the message (or, if
// you leave it out, with the code's standard description, such as "Not
// Found").
//
// Keg itself reports errors the same way. For example, when a request's path
// matches no route, keg answers with a 404, and when a parameter is invalid,
// such as `abc` for the `id: Int` above, keg answers with a 400 and a message
// saying what's wrong.

// #### A custom error handler
//
// To change how errors look, give the server an *error handler*: a function
// that receives the request and the error, and returns the response to send.
// It handles all errors of the server, whether they come from `keg.abort`, from
// keg itself, or from a bug in your code.
//
// A bug shows up as an exception other than `keg.HttpException`. Its message
// is not meant for the client, and could reveal details about your server,
// such as file paths or database queries, so it should never be part of the
// response. Keg's default handler logs it and answers "Internal Server Error".
//snippet:start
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
//snippet:end
/* usage snippet
$ curl "http://localhost:8080/doesnotexist" -i
HTTP/1.1 404 Not Found
...
Sorry, that didn't work: No route for /doesnotexist
*/
/* usage snippet
$ curl "http://localhost:8080/fail" -i
HTTP/1.1 500 Internal Server Error
...
Something went wrong on our side, sorry!
*/

// The error handler is passed to the server when it is created (see `main`
// below). Make sure it doesn't throw exceptions itself: there would be nothing
// left to turn them into a response, and the client would see the connection
// closed.

// #### Errors of a configuration trait
//
// An application often has parts that should report errors differently. For
// example, a JSON API should answer with JSON errors, while the rest of the
// site answers with HTML pages.
//
// Remember that a configuration trait (see "Configuration traits" above)
// decides how its endpoints are called. Its `wrap` method runs around each of
// them, so it can catch their errors, before they reach the server's error
// handler:
//snippet:start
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
//snippet:end
/* usage snippet
$ curl "http://localhost:8080/api/users/3"
{"error":"No such user"}
*/
/* usage snippet
$ curl "http://localhost:8080/api/users/abc"
{"error":"Invalid integer in path"}
*/

// A trait's own parameter types can reject a request too. Their `fromRequest`
// returns either the parameter's value (`Right`) or the response to send
// instead (`Left`). With a helper like `fail` above, these rejections look like
// the trait's other errors:
//snippet:start
case class ApiKey(key: String)

given api.FromRequest[ApiKey] with
  def fromRequest(req: keg.Request, ctx: api.Context) =
    req.headers.get("x-api-key") match
      case Some(key) => Right(ApiKey(key))
      case None      => Left(api.fail(401, "Missing API key"))

@api.get("/api/secret")
def secret(key: ApiKey) =
  ujson.Obj("secret" -> 42)
//snippet:end
/* usage snippet
$ curl "http://localhost:8080/api/secret" -i
HTTP/1.1 401 Unauthorized
...
{"error":"Missing API key"}
*/

//snippet:start
val routes = keg.routes()

@main
def main() =
  val server = keg.Server(routes, handleError = handleError)
  server.start()
//snippet:end
