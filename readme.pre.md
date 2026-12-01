# keg

A small web framework, merging ideas from
[flask](https://flask.palletsprojects.com/en/stable/),
[rocket](https://rocket.rs/) and especially reusing many ideas from
[cask](https://github.com/com-lihaoyi/cask).

[include:simple]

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
- [Raw endpoints](#raw-endpoints)
- [Interceptors](#interceptors)
- [Transports](#transports)
- [Forms](#forms)
- [JSON](#json)
- [Static assets](#static-assets)
- [Debug mode and live reload](#debug-mode-and-live-reload)

### Basics

[include:basics]

### Request routing

[include:routing]

### Reading request data

[include:types]

### Returning responses

[include:responsetypes]

### Configuration traits

[include:configtraits]

### Managing state and structuring application

[include:state]

### Error handling

[include:errors]

### Websockets

[include:websockets]

#### Broadcasting to many clients

[include:wsbroadcast]

#### Two threads on one connection

[include:wsticker]

#### Detecting dead connections

[include:wsheartbeat]

#### Request/response

[include:wsrpc]

#### Streaming progress

[include:wsprogress]

### Cookies, session, and flash data

[include:sessionflash]

### TLS and mTLS

[include:tls]

### Raw endpoints

[include:endpoints]

### Interceptors

[include:interceptors]

### Transports

[include:transports]

### Forms

[include:forms]

### JSON

[include:json]

### Static assets

[include:static]

### Debug mode and live reload

Keg has a built-in debug mode that activates extra developer tooling. It is
enabled automatically when either the `KEG_DEBUG` or `DEBUG` environment
variable is set, or by passing `debugMode = true` to `keg.Server`:

```scala
val server = keg.Server(keg.routes(), debugMode = true)
```

In debug mode, keg changes the following behaviour:

- Error responses include the exception message rather than a generic body.
- Custom recovery handlers are ignored so that raw error details are always
  surfaced.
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
- the routing logic and HTTP request/response modeling are in `main` and `model`
- low-level backend servers in `transport`

Commonly used definitions are exported as top level definitions in the `keg.*`
package, this way a user can write `keg.Request` instead of `keg.model.Request`.

Package dependencies:

```mermaid
graph LR
  derivation
  model
  main
  transport
  util

  derivation --> model
  main --> model
  main --> transport
  transport --> model
```

Derivation and model layers are to be considered as library layers, no logging
or side-effecting is allowed; those are reserved for main and transport.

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

These are abstracted by a type alias `RawResponse`, which is what an endpoint
must return at the end of the day.

Even though a simple endpoint will always need to return a `Response[Data]`,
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
