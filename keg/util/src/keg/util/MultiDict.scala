package keg.util

/**
  * A multidict is a map that can associate a sequence of values to a given key.
  * Access by default returns the first value associated to a key, but all the
  * values can be accessed through `getAll`.
  *
  * All operations are strict. A key whose sequence of values is empty is
  * treated as absent.
  *
  * @tparam K the type of keys
  * @tparam V the type of values
  */
case class MultiDict[K, V](underlying: collection.Map[K, Iterable[V]]):

  def get(key: K): Option[V] = underlying.get(key).flatMap(_.headOption)
  def getOrElse(key: K, default: => V): V = get(key).getOrElse(default)
  def getAll(key: K): Iterable[V] = underlying.getOrElse(key, Seq.empty)

  def contains(key: K): Boolean = get(key).isDefined

  def apply(key: K): V = get(key).getOrElse(throw new NoSuchElementException(s"key not found: $key"))

  def map(fn: (K, V) => (K, V)): MultiDict[K, V] =
    MultiDict.fromPairs(items.map(fn.tupled))

  def flatMap(fn: (K, V) => Seq[(K, V)]): MultiDict[K, V] =
    MultiDict.fromPairs(items.flatMap(fn.tupled))

  def mapValues(fn: V => V): MultiDict[K, V] =
    MultiDict(underlying.map((k, vs) => k -> vs.map(fn)))

  /** Values of keys which are mapped to the same key are merged. */
  def mapKeys(fn: K => K): MultiDict[K, V] =
    MultiDict.fromPairs(items.map((k, v) => fn(k) -> v))

  def filterKeys(fn: K => Boolean): MultiDict[K, V] =
    MultiDict(underlying.filter((k, _) => fn(k)))

  /** Keys left without any value are removed. */
  def filterValues(fn: V => Boolean): MultiDict[K, V] =
    MultiDict.fromPairs(items.filter((_, v) => fn(v)))

  /** Keys left without any value are removed. */
  def filter(fn: (K, V) => Boolean): MultiDict[K, V] =
    MultiDict.fromPairs(items.filter(fn.tupled))

  def keys: Iterable[K] = underlying.collect { case (k, vs) if vs.nonEmpty => k }
  def values: Seq[V] = items.map(_._2)

  /** All key-value pairs. The values of each key are in order. */
  def items: Seq[(K, V)] = underlying.toSeq.flatMap((k, vs) => vs.map(v => k -> v))

  def isEmpty: Boolean = !underlying.exists((_, vs) => vs.nonEmpty)
  def nonEmpty: Boolean = !isEmpty

object MultiDict:
  def empty[K, V]: MultiDict[K, V] = MultiDict(Map.empty)

  /** Builds a multidict from key-value pairs. The values of each key keep the
    * order in which they appear in `pairs`. */
  def fromPairs[K, V](pairs: Iterable[(K, V)]): MultiDict[K, V] =
    // toSeq: groupMap builds values with the factory of `pairs`, which may be
    // a mutable collection
    MultiDict(pairs.groupMap(_._1)(_._2).map((k, vs) => k -> vs.toSeq))
