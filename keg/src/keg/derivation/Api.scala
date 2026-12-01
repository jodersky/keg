package keg.derivation

import keg.model.Request

trait Api extends StandardFroms with ExtraFroms:
  type Context = Unit
  def parseContext(request: Request): Context = ()
