package keg.main

import keg.model.{Accept, Endpoint}
import collection.mutable as m

/** A higher-level wrapping of DispatchTrie: the endpoints of a path are
  * stored by what they accept.
  */
class EndpointDispatch:
  import EndpointDispatch.*

  private val trie = DispatchTrie[m.Map[Accept, AddedEndpoint]]()

  def add(ep: Endpoint): Unit =
    val segs = keg.util.Util.splitPath(ep.path)
    val (mmap, params) = trie.getOrElseUpdate(segs, m.Map())

    val value = AddedEndpoint(ep, params)

    for accept <- ep.accepts do
      mmap.get(accept) match
        case Some(existing) =>
          val meta = existing.ep.meta
          throw IllegalArgumentException(
            s"error adding endpoint '/${segs.mkString("/")}' for $accept (${meta}): another endpoint already accepts it at the same path"
          )
        case None =>
          mmap(accept) = value

  /** The endpoint for a request: the endpoint that accepts it exactly, or,
    * for a request with an HTTP method, the endpoint that accepts any method.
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

  /** Whether an endpoint matches the path, for any method. */
  def matchesPath(path: collection.IndexedSeq[String]): Boolean =
    trie.lookup(path).exists(_.value.nonEmpty)

object EndpointDispatch:
  // some information such as parameter names can only
  // be known after and endpoint has been added
  private class AddedEndpoint(
    val ep: Endpoint,
    var paramNames: Seq[String]
  )

  case class LookupResult(
    ep: Endpoint,
    bindings: Map[String, String],
    remainingPathSegments: collection.IndexedSeq[String]
  )
