package app

import java.nio.file.Path

// Support for HTTPS is built in. You just need to provide a certificate and key
// as standard PEM files, and give a listener TLS settings with `keg.Tls.Files`.
// The certificate file can be followed by the intermediate certificates of its
// chain (e.g. a `fullchain.pem`).
//snippet:start
@keg.get("/hello")
def hello() =
  "hello world\n"

val server = keg.Server(
  keg.routes(),
  listeners = Seq(
    keg.Listener.Tcp(
      port = 8443,
      tls = Some(keg.Tls.Files(
        key = Path.of("creds/server.key"),
        cert = Path.of("creds/server.crt")
      ))
    )
  )
)
//snippet:end
/* usage snippet
$ curl "https://localhost:8443/hello" --cacert creds/server-ca.crt
hello world
*/
// A server with certificates for several names can give several identities
// (each a key and a certificate): the one for the name the client asks for
// (SNI) is chosen, else the first.
//
// ```scala
// keg.Tls.Files(Seq(
//   keg.Tls.Identity(Path.of("a.key"), Path.of("a.crt")),
//   keg.Tls.Identity(Path.of("b.key"), Path.of("b.crt"))
// ))
// ```

// Changes to the files are picked up automatically, for new connections. This
// means that if a certificate is updated (by an automated process for
// example), the new certificate will be seamlessly used and no restart of the
// server is required. If the new files are invalid, e.g. the key doesn't match
// the certificate, the server keeps the previous ones and logs a warning.

// It's also possible to use a client certificate for authentication. Add the
// certificates of the authorities you trust for client certificates, and ask
// clients for one with `clientAuth`:
//snippet:start
val serverWithClientAuth = keg.Server(
  keg.routes(),
  listeners = Seq(
    keg.Listener.Tcp(
      port = 8443,
      tls = Some(keg.Tls.Files(
        key = Path.of("creds/server.key"),
        cert = Path.of("creds/server.crt"),
        clientCas = Seq(Path.of("creds/client-ca.crt")),
        clientAuth = keg.ClientAuth.Requested
      ))
    )
  )
)

// You can then access the client certificate in your routes.
@keg.get("/whoami")
def whoami(req: keg.Request) =
  req.clientCertificate match
    case Some(cert) => s"Your client certificate subject is: ${cert.subject}\n"
    case None => "No client certificate provided\n"
//snippet:end
/* usage snippet
$ curl "https://localhost:8443/whoami" --cacert creds/server-ca.crt --cert creds/client.crt --key creds/client.key
Your client certificate subject is: CN=client
*/

// > [!IMPORTANT]
// >
// > **It is up to your application to check for the presence of a client
// > certificate**: with `ClientAuth.Requested`, keg still accepts requests
// > without a client certificate. It only guarantees that if
// > `request.clientCertificate` is `Some(cert)` that it has been signed by one
// > of the specified CAs and not expired. Use `ClientAuth.Required` to refuse
// > clients without a certificate during the TLS handshake.

@main
def main() =
  serverWithClientAuth.start() // we only use this one to test, it also does the non-mutual TLS tests
