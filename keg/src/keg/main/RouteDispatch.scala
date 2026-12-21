package keg.main

import keg.model.{Accept, Route}
import collection.mutable as m

/** A higher-level wrapping of DispatchTrie: the routes of a path are
  * stored by what they accept.
  */
class RouteDispatch:
  import RouteDispatch.*

  private val trie = DispatchTrie[m.Map[Accept, AddedRoute]]()

  def add(ep: Route): Unit =
    val segs = keg.util.Util.splitPath(ep.path)
    val (mmap, params) = trie.getOrElseUpdate(segs, m.Map())

    val value = AddedRoute(ep, params)

    for accept <- ep.accepts do
      mmap.get(accept) match
        case Some(existing) =>
          val meta = existing.ep.meta
          throw IllegalArgumentException(
            s"error adding route '/${segs.mkString("/")}' for $accept (${meta}): another route already accepts it at the same path"
          )
        case None =>
          mmap(accept) = value

  /** The route for a request: the route that accepts it exactly, or,
    * for a request with an HTTP method, the route that accepts any method.
    *
    * @param request what the request is: `Accept.Method` or `Accept.Websocket`
    */
  private[keg] def lookup(path: collection.IndexedSeq[String], request: Accept): Option[LookupResult] =
    trie.lookup(path) match
      case None => None
      case Some(result) =>
        val found = result.value.get(request).orElse:
          request match
            case _: Accept.Method => result.value.get(Accept.AnyMethod)
            case _ => None
        found.map: ok =>
          LookupResult(ok.ep, ok.paramNames.zip(result.bindings).toMap, result.remainingPathSegments)

  /** Whether a route matches the path, for any method. */
  def matchesPath(path: collection.IndexedSeq[String]): Boolean =
    trie.lookup(path).exists(_.value.nonEmpty)

object RouteDispatch:
  // some information such as parameter names can only
  // be known after and route has been added
  private class AddedRoute(
    val ep: Route,
    var paramNames: Seq[String]
  )

  case class LookupResult(
    ep: Route,
    bindings: Map[String, String],
    remainingPathSegments: collection.IndexedSeq[String]
  )
