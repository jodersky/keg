package keg

export keg.model.Request
export keg.model.Response
export keg.model.Data
export keg.model.ClientCertificate
export keg.model.UploadFormData
export keg.model.Cookie
export keg.model.WsResponse
export keg.model.HttpExchangeResponse
export keg.model.BodyOptions
export keg.httpd.Headers
export keg.httpd.DataRate
export keg.model.Scope
export keg.model.Route
export keg.model.Accept
export keg.model.RouteMeta
export keg.model.RawResponse
export keg.model.Static
export keg.model.MimeTypes
export keg.model.Ws
export keg.model.HttpException
export keg.model.abort
export keg.model.WsConnection

export keg.main.Server
export keg.main.Handler
export keg.main.Secret
export keg.main.Interceptor
export keg.httpd.Listener
export keg.httpd.Tls
export keg.httpd.ClientAuth

object default extends keg.derivation.Api
export default.route
export default.get
export default.post
export default.put
export default.delete
export default.patch
export default.websocket
export default.FromPath
export default.FromRequest
export default.FromBody
export default.ToResponse

export keg.derivation.routes
export keg.derivation.Api
export keg.derivation.BodyLimits

// export keg.forms.FormResult
export keg.forms.FormData
// export keg.forms.FormPart
// export keg.forms.FromForm


def urlEncode(s: String): String =
  java.net.URLEncoder.encode(s, "UTF-8")

def urlDecode(s: String): String =
  java.net.URLDecoder.decode(s, "UTF-8")

export keg.util.url
