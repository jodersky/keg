package keg.derivation

import scala.quoted.Expr
import scala.quoted.Type
import scala.quoted.Quotes
import keg.model.RawResponse

def routesImpl()(using q: Quotes) =
  import q.reflect.*

  // the class (or object) in which `routes()` is called, whose annotated
  // methods are collected
  var owner = Symbol.spliceOwner
  while !owner.isClassDef do owner = owner.owner
  val container = This(owner)

  val eps = for
    m <- container.symbol.declaredMethods
    annot <- m.annotations
    if annot.tpe <:< TypeRepr.of[keg.derivation.BaseApi#request]
  yield
    endpointImpl(m, annot)

  Expr.ofSeq(eps)

/** Generate an endpoint for the given method.
  *
  * Assuming the method is defined as:
  *
  * ```scala
  * @app.get("/info/:org/:id")
  * def getUser(org: String, id: Int, user: User): keg.model.Response = ???
  * ```
  *
  * then the generated invoke function will be equivalent to:
  * ```scala
  * (request: keg.model.Request) =>
  *   app.wrap(request, (ctx: app.Context) =>
  *     var org: String = ""
  *     var id: Int = 0
  *     var user: User = null
  *
  *     summon[app.FromPath[String]].fromPath(request.pathParams("org"), ctx) match
  *       case Right(value) => org = value
  *       case Left(reply) => return reply
  *     summon[app.FromPath[Int]].fromPath(request.pathParams("id"), ctx) match
  *       case Right(value) => id = value
  *       case Left(reply) => return reply
  *     summon[app.FromRequest[User]].fromRequest(request, ctx) match
  *       case Right(value) => user = value
  *       case Left(reply) => return reply
  *
  *     summon[app.ToResponse[keg.model.Response]].toResponse(getUser(org, id, user), ctx)
  *   )
  * ```
  *
  * A parameter extracted by a `FromBody` (a `FromRequest` that reads the
  * body) is extracted last, whatever its position; at most one is allowed.
  */
def endpointImpl(using qctx: Quotes)(
  method: qctx.reflect.Symbol,
  annot: qctx.reflect.Term,
): Expr[keg.model.Endpoint] =
  import qctx.reflect.*

  val prefix: Ref = annot.tpe match
    case TypeRef(prefix: TermRef, _) =>
      Ref.term(prefix)
    case _ => report.errorAndAbort("Unexpected annotation type: " + annot.tpe.show)

  val path: String = annot match
    case Apply(_, Nil) => "" // no path argument (this is sort of a hack to support NotFound, etc)
    case Apply(_, pathArg :: _) =>
      pathArg match
        case Literal(StringConstant(path)) => path
        case _ =>
          report.errorAndAbort("Path is not a string literal: " + pathArg.show, pathArg.pos)
    case _ =>
      report.errorAndAbort(s"Unexpected annotation structure: ${annot.show}")

  val dynamicSegments =
    path.split("/").toSeq.filter(_.startsWith(":")).map(_.drop(1))

  val mt = method.termRef.widenTermRefByName.asInstanceOf[MethodType].resType.widenTermRefByName

  val toResponseTpe = TypeSelect(
    prefix,
    "ToResponse"
  ).tpe.appliedTo(mt)

  val contextTpe = TypeSelect(prefix, "Context").tpe
  val replyTpe = TypeSelect(prefix, "Reply").tpe

  val toResponse = Implicits.search(toResponseTpe) match
    case success: ImplicitSearchSuccess =>
      success.tree//.asExprOf[keg.derivation.BaseApi#ToResponse[?]]
    case failure: ImplicitSearchFailure =>
      report.errorAndAbort(
        s"No given instance of ToResponse[${mt.show}] found for method '${method.name}'",
        method.pos.get
      )

  def paramChecks(
    owner: Symbol,
    prefix: Ref,
    ctx: Term,
    valss: List[List[Symbol]],
    req: Expr[keg.model.Request]
  ) =
    given Quotes = owner.asQuotes

    for (params, vals) <- method.paramSymss.zip(valss) yield
      for (param, v) <- params.zip(vals) yield
        val paramType = v.termRef.widenTermRefByName
        ((paramType.asType, replyTpe.asType): @unchecked) match
          case ('[t], '[r]) =>
            if dynamicSegments.contains(param.name) then
              val fromPathType = TypeSelect(
                prefix,
                "FromPath"
              ).tpe.appliedTo(paramType)
              Implicits.search(fromPathType) match
                case success: ImplicitSearchSuccess =>
                  '{
                    val str = $req.pathParams(${Expr(param.name)})
                    // val fp = ${success.tree.asExprOf[keg.derivation.BaseApi#FromPath[t]]}

                    ${
                      // this is equivalent to `fp.fromPath(str, ctx)`, but we have to jump through some hoops to convince the compiler that the types line up here
                      Apply(
                        Select.unique(success.tree, "fromPath"),
                        List(
                          'str.asTerm,
                          ctx
                        )
                      ).asExprOf[Either[r, t]]
                    } match
                      case Right(value) =>
                        ${Assign(Ref(v), 'value.asTerm).asExpr}
                      case Left(reply) =>
                        ${Return('{reply}.asTerm, owner).asExpr}
                  }.asTerm -> None

                case failure: ImplicitSearchFailure =>
                  report.errorAndAbort(
                    s"No given instance of FromPath[${paramType.show}] found for parameter '${param.name}'",
                    param.pos.get
                  )
            else
              val fromRequestType = TypeSelect(
                prefix,
                "FromRequest"
              ).tpe.appliedTo(paramType)

              // a FromBody is a FromRequest: recognized by the instance's type
              val fromBodyType = TypeSelect(
                prefix,
                "FromBody"
              ).tpe.appliedTo(paramType)

              Implicits.search(fromRequestType) match
                case success: ImplicitSearchSuccess =>
                  val readsBody = success.tree.tpe.widen <:< fromBodyType
                  '{
                    // val fr = ${success.tree.asExprOf[keg.derivation.BaseApi#FromRequest[t]]}
                    ${
                      // this is equivalent to `fr.fromRequest(req, ctx)`, but we have to jump through some hoops to convince the compiler that the types line up here
                      Apply(
                        Select.unique(success.tree, "fromRequest"),
                        List(
                          req.asTerm,
                          ctx
                        )
                      ).asExprOf[Either[r, t]]
                    } match
                      case Right(value) =>
                        ${Assign(Ref(v), 'value.asTerm).asExpr}
                      case Left(reply) =>
                        ${Return('{reply}.asTerm, owner).asExpr}
                  }.asTerm -> Option.when(readsBody)(param.name)
                case failure: ImplicitSearchFailure =>
                  report.errorAndAbort(
                    s"No given instance of FromRequest[${paramType.show}] found for parameter '${param.name}'",
                    param.pos.get
                  )

  // the body of the function passed to `wrap`: extract the parameters, call
  // the method, convert its return value
  def nextBody(sym: Symbol, ctx: Term, req: Term): Term =
    val valSymss = for paramss <- method.paramSymss yield
      for param <- paramss yield
        Symbol.newVal(
          parent = sym,
          name = param.name + "$value",
          tpe = param.termRef.widenTermRefByName,
          flags = Flags.Mutable,
          privateWithin = Symbol.noSymbol
        )

    val valDefss = for (paramss, valss) <- method.paramSymss.zip(valSymss) yield
      for (param, v) <- paramss.zip(valss) yield
        val rhs = param.termRef.widenTermRefByName match
          case t if t =:= TypeRepr.of[Byte] => Literal(ByteConstant(0))
          case t if t =:= TypeRepr.of[Short] => Literal(ShortConstant(0))
          case t if t =:= TypeRepr.of[Int] => Literal(IntConstant(0))
          case t if t =:= TypeRepr.of[Long] => Literal(LongConstant(0L))
          case t if t =:= TypeRepr.of[Char] => Literal(CharConstant('\u0000'))
          case t if t =:= TypeRepr.of[Boolean] => Literal(BooleanConstant(false))
          case t if t =:= TypeRepr.of[Float] => Literal(FloatConstant(0.0f))
          case t if t =:= TypeRepr.of[Double] => Literal(DoubleConstant(0.0))
          case t => Literal(NullConstant())
        ValDef(v, Some(rhs))

    val base: Term = Ref(method)
    val argss = for vals <- valSymss yield
      for v <- vals yield Ref(v)
    val application = argss.foldLeft(base)((lhs, args) => Apply(lhs, args))

    val conversion = Apply(
      Select.unique(toResponse, "toResponse"),
      List(application, ctx)
    )

    // Parameters are extracted in order, except the one reading the body
    // (a FromBody): it comes last, so that the others can reject the
    // request before the body is received.
    val checks = paramChecks(sym, prefix, ctx, valSymss, req.asExprOf[keg.model.Request]).flatten
    val bodyParams = checks.flatMap(_._2)
    if bodyParams.length > 1 then
      val names = bodyParams.map(n => s"'$n'")
      report.errorAndAbort(
        s"Only one parameter can read the request body, but ${names.init.mkString(", ")} and ${names.last} do",
        method.pos.get
      )
    val ordered = checks.filter(_._2.isEmpty).map(_._1) ++ checks.filter(_._2.nonEmpty).map(_._1)

    Block(valDefss.flatten ++ ordered, conversion)

  val invokeFunc = Lambda(
    Symbol.spliceOwner,
    MethodType(List("request"))(
      _ => List(TypeRepr.of[keg.model.Request]),
      _ => TypeRepr.of[keg.model.RawResponse]
    ), {
      case (sym, List(req: Term)) =>
        val next = Lambda(
          sym,
          MethodType(List("ctx"))(_ => List(contextTpe), _ => replyTpe), {
            case (nextSym, List(ctx: Term)) => nextBody(nextSym.asInstanceOf[Symbol], ctx, req)
            case _ => ???
          }
        )
        Apply(Select.unique(prefix, "wrap"), List(req, next))
      case _ => ???
    }
  ).asExprOf[keg.model.Request => keg.model.RawResponse]

  '{
    keg.model.Endpoint(
      path = ${Expr(path)},
      methods = ${annot.asExprOf[keg.derivation.BaseApi#request]}.methods,
      invoke = ${invokeFunc},
      meta = keg.model.EndpointMeta(
        file = ${Expr(method.pos.get.sourceFile.path)},
        line = ${Expr(method.pos.get.startLine + 1)},
        column = ${Expr(method.pos.get.startColumn + 1)},
        function = ${Expr(method.fullName)}
      )
    )
  }
