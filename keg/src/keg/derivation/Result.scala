package keg.derivation

import keg.model.RawResponse

/** The outcome of extracting a value from a request, see `FromRequest`. */
enum Result[+A]:

  /** Continue processing the request, returning a value of type `A`. */
  case Continue(value: A)

  /** The parameter could not be read for some reason. */
  case Abort(code: Int, message: String)

  /** Respond immediately with the given response. */
  case Respond(response: RawResponse)

  def map[B](f: A => B): Result[B] = this match
    case Continue(value) => Continue(f(value))
    case Abort(code, message) => Abort(code, message)
    case Respond(response) => Respond(response)

  def flatMap[B](f: A => Result[B]): Result[B] = this match
    case Continue(value) => f(value)
    case Abort(code, message) => Abort(code, message)
    case Respond(response) => Respond(response)
