# RFC 5 - Mark the parameters that read the request body

status
: implemented

## Summary

This RFC proposes `FromBody`, a subtype of `FromRequest` for the instances that
read the request body. The `routes()` macro still looks up a `FromRequest` for
each parameter, but if the instance it finds is a `FromBody`, it runs it after
all other parameters have been extracted, regardless of where it appears in the
parameter list, and it allows at most one such parameter per endpoint.

## Background

The `routes()` macro turns each annotated method into an endpoint. For every
parameter, it looks up a type class instance in the endpoint's config object
(e.g. `keg.default`, or a user's own `Api`):

- `FromPath[A]` for parameters named after a dynamic path segment;
- `FromRequest[A]` for all other parameters.

Each instance returns a `Result[A]`: `Continue(value)`, `Abort(code, message)`
or `Respond(response)`. The generated code calls the instances in the order of
the parameters, and stops at the first one that doesn't continue.

`FromRequest` instances do two different things. Some read only the request's
metadata: `Request` or `Context`. Others read the body: `String`, `Array[Byte]`,
`InputStream`, `geny.Readable`, forms (`FormData`, `UploadFormData`), JSON
(`ujson.Value` and any type with a upickle `Reader`). Nothing in the type
distinguishes the two.

A request body is a stream: it can be opened once, and opening it a second time
throws an `IllegalStateException`.

## Motivation

1. **The body may be read before the request is rejected.** Parameters are
   extracted in order, so in

   ```scala
   @app.post("/upload")
   def upload(form: keg.UploadFormData, user: User) = ...
   ```

   the whole upload (by default up to 100 MiB) is received and written to disk
   before `User`'s `FromRequest` finds that the client isn't logged in and
   answers 401. Any client can make the server do that work. The fix today is
   to declare the parameters in the "right" order, which nothing checks, and
   which reads as an arbitrary rule to someone who doesn't know about it.

2. **"At most one parameter reads the body" is not enforced.** `FromRequest`'s
   own documentation says that only one instance should read the body, and that
   there is "currently no way to enforce this statically". An endpoint with two
   body parameters, such as `def f(a: String, b: ujson.Value)`, compiles, and
   fails on every request: the second instance can't open the body again, and
   the client gets a 500.

3. **Reading the code doesn't tell which parameter consumes the body.** Whether
   `def f(x: Foo)` reads the body depends on which `FromRequest[Foo]` is found,
   possibly the generic JSON instance. Marking body instances makes it part of
   the instance's type.

## Proposal

### The type class

`BaseApi` gains a subtype of `FromRequest`:

```scala
/** A `FromRequest` that reads the request's body.
  *
  * An endpoint has at most one parameter extracted by a `FromBody`, and it is
  * extracted after all others.
  */
trait FromBody[+A] extends FromRequest[A]
```

It adds nothing to `FromRequest`: an instance implements `fromRequest`, and
can continue with a value, abort with a status, or respond. It only marks the
instance as one that reads the body. Like `FromRequest`, it is defined in
`BaseApi`, so each config object has its own instances, e.g. with its own
`limits`.

`FromRequest`'s contract becomes: an instance that reads the body must be a
`FromBody`.

### What the macro generates

The lookup doesn't change: a `FromPath` for parameters named after a dynamic
path segment, a `FromRequest` for all others. Since `FromBody` is a subtype,
`FromBody` instances are candidates of the `FromRequest` lookup, and the usual
rules of implicit resolution choose between them and plain `FromRequest`s.

The macro then checks the type of each instance it found:

- if more than one is a `FromBody`, it reports a compile error naming the
  parameters, e.g. "only one parameter can read the request body, but both 'a'
  and 'b' do";
- it generates the `FromPath` and plain `FromRequest` calls in the order of the
  parameters, as today, followed by the `FromBody` call, if any.

An endpoint without a body parameter generates the same code as today.

The check is on the static type of the instance, as the given declares it. A
given declared as `given FromRequest[A] = new FromBody[A] ...` is treated as a
plain `FromRequest`, so body instances must be declared with their type, e.g.
`given FromBody[A] with ...`.

Keeping a single lookup preserves how types with several instances are resolved
today. This matters for the generic JSON instance, which applies to every type
with a upickle `Reader`. A `User` with a `ReadWriter` and a `FromRequest[User]`
that looks up the logged-in user in the session has two candidates, and the
JSON instance is defined with a lower priority, so it loses: `User` stays a
session lookup.

### Instances that move

The body-reading instances of `StandardFroms`, `LowPriorityFroms` and
`ExtraFroms` become `FromBody` instances, with the same behavior, limits and
priorities:

| type | reads |
| --- | --- |
| `String`, `Array[Byte]` | the whole body, up to `limits.maxBodySize` |
| `InputStream`, `geny.Readable` | the body as a stream |
| `keg.forms.FormData` | a url-encoded or multipart form |
| `UploadFormData` | a multipart form with files |
| `ujson.Value`, `ujson.Obj`, `ujson.Arr` | JSON |
| any `A` with a upickle `Reader` (low priority) | JSON |

`Request` and `Context` stay `FromRequest` instances. An endpoint that takes the
`Request` can still read the body itself in the method's body.

### Migration

User-defined `FromRequest` instances that read the body keep compiling and
working as before; they are only not reordered, and not counted by the
"one body parameter" check. They should be declared as `FromBody` instead,
which changes only the name of the trait they extend.

An endpoint that already has two body parameters fails to compile instead of
failing on every request.

## Alternatives considered

### Ordering by convention

Keep a single `FromRequest` and document that body parameters go last. This
changes nothing in the framework, but leaves all three problems of the
motivation in place: the order is unchecked, and so is the number of body
parameters.

### A separate type class

Make `FromBody` a type class of its own, unrelated to `FromRequest`, with its
own method:

```scala
trait FromBody[+A]:
  def fromBody(req: Request, ctx: Context): Result[A]
```

The macro would look up a `FromRequest`, and if there is none, a `FromBody`
(or the other way around). Instances would say even more plainly what they do.

The two lookups are the problem. Instances of different type classes don't
compete in implicit resolution, so the order of the lookups decides alone. For
the `User` above, the generic JSON `FromBody[User]` and the session
`FromRequest[User]` both exist:

- looking up `FromBody` first parses `User` from the request body instead of
  the session, which lets the client choose who it is;
- looking up `FromRequest` first works for this case, but hard-codes a
  priority that a subtype gets from the instances' own definitions.

### Prior art

Axum (Rust) makes the same split: `FromRequestParts` extractors see only the
request's head, and at most one `FromRequest` extractor consumes the body. It
enforces the order at compile time, by requiring the body extractor to be the
last argument. Keg can instead reorder, since the macro generates the calls.
