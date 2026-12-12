package keg.derivation

import keg.model.Request

trait ExtraFroms extends StandardFroms:

  given jsonValueFromRequest: FromBody[ujson.Value] with
    def fromRequest(req: Request, ctx: Context): Either[Reply, ujson.Value] =
      Right(readJson(req)(ujson.read(_)))

  given jsonObjFromRequest: FromBody[ujson.Obj] with
    def fromRequest(req: Request, ctx: Context): Either[Reply, ujson.Obj] =
      jsonValueFromRequest.fromRequest(req, ctx).flatMap: value =>
        value match
          case obj: ujson.Obj => Right(obj)
          case _ => keg.abort(400, "Expected JSON object")

  given jsonArrFromRequest: FromBody[ujson.Arr] with
    def fromRequest(req: Request, ctx: Context): Either[Reply, ujson.Arr] =
      jsonValueFromRequest.fromRequest(req, ctx).flatMap: value =>
        value match
          case arr: ujson.Arr => Right(arr)
          case _ => keg.abort(400, "Expected JSON array")
