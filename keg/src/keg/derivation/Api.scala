package keg.derivation

import keg.model.Request

/** The default config trait: no context, raw replies, and all built-in
  * instances.
  */
trait Api extends StandardFroms with RawReplies with ExtraFroms:
  type Context = Unit

  def wrap(req: Request, next: Context => Reply): Reply = next(())
