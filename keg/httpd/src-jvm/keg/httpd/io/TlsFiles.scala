package keg.httpd
package io

import java.lang.System.Logger.Level
import java.net.Socket
import java.nio.charset.StandardCharsets.US_ASCII
import java.nio.file.{ClosedWatchServiceException, FileSystems, Files, Path, WatchKey}
import java.nio.file.StandardWatchEventKinds.{ENTRY_CREATE, ENTRY_MODIFY}
import java.security.{GeneralSecurityException, KeyFactory, KeyStore, Principal, PrivateKey, Signature}
import java.security.cert.{CertificateFactory, X509Certificate}
import java.security.spec.{InvalidKeySpecException, PKCS8EncodedKeySpec}
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.*
import scala.util.control.NonFatal

/** The credentials of [[Tls.Files]]: read from PEM files, and reloaded when
  * they change.
  */
private[httpd] object TlsFiles:

  /** How long to wait for further changes before reloading, so that files
    * replaced one after another are read once they have all been replaced.
    */
  private val SettleMillis = 100L

  /** Read the credentials of `files`, and reload them when they change until
    * the returned watcher is closed.
    *
    * @throws java.io.IOException if a file can't be read
    * @throws GeneralSecurityException if a file is invalid
    */
  def load(files: Tls.Files): (Tls.Context, AutoCloseable) =
    val initial = read(files)
    val keyManager = ReloadableKeyManager(initial.keyManager)
    val trustManager = initial.trustManager.map(ReloadableTrustManager(_))
    val context = SSLContext.getInstance("TLS")
    // no trust managers: no client certificate is accepted (none is asked for)
    context.init(Array(keyManager), trustManager.toArray, null)

    val watcher = Watcher(files): () =>
      val next = read(files)
      keyManager.set(next.keyManager)
      for tm <- trustManager; next <- next.trustManager do tm.set(next)
    (Tls.Context(context, files.clientAuth), watcher)

  private final class Credentials(
    val keyManager: X509ExtendedKeyManager,
    val trustManager: Option[X509ExtendedTrustManager]
  )

  private def read(files: Tls.Files): Credentials =
    val keys = KeyStore.getInstance("PKCS12")
    keys.load(null, null)
    // in order: PKCS12 key stores keep it, and the key manager falls back to
    // the first identity
    for (identity, i) <- files.identities.zipWithIndex do
      val key = readKey(identity.key)
      val chain = readCertificates(identity.cert)
      checkMatch(key, chain.head, identity)
      keys.setKeyEntry(s"identity-$i", key, Array.emptyCharArray, chain.toArray)
    // PKIX, not the default (SunX509): it chooses by SNI, and prefers
    // certificates that haven't expired
    val kmf = KeyManagerFactory.getInstance("PKIX")
    kmf.init(keys, Array.emptyCharArray)

    val trustManager = Option.when(files.clientCas.nonEmpty):
      val cas = KeyStore.getInstance("PKCS12")
      cas.load(null, null)
      for (ca, i) <- files.clientCas.flatMap(readCertificates).zipWithIndex do
        cas.setCertificateEntry(s"ca-$i", ca)
      val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm)
      tmf.init(cas)
      only[X509ExtendedTrustManager](tmf.getTrustManagers)

    Credentials(only[X509ExtendedKeyManager](kmf.getKeyManagers), trustManager)

  private def only[A](managers: Array[? <: AnyRef])(using ct: reflect.ClassTag[A]): A =
    managers.collectFirst { case m: A => m }.getOrElse:
      throw GeneralSecurityException(s"no ${ct.runtimeClass.getSimpleName} available")

  // --- PEM -------------------------------------------------------------------

  private val Block = """-----BEGIN ([A-Z0-9 ]+)-----([A-Za-z0-9+/=\s]*)-----END \1-----""".r

  /** The PEM blocks of a file: their labels and contents. */
  private def blocks(path: Path): Seq[(String, Array[Byte])] =
    val text = String(Files.readAllBytes(path), US_ASCII)
    Block.findAllMatchIn(text).toSeq.map: m =>
      val bytes =
        try java.util.Base64.getMimeDecoder.decode(m.group(2))
        catch case e: IllegalArgumentException => throw GeneralSecurityException(s"$path: invalid PEM: ${e.getMessage}")
      (m.group(1), bytes)

  private def readCertificates(path: Path): Seq[X509Certificate] =
    val factory = CertificateFactory.getInstance("X.509")
    val certs = blocks(path).collect:
      case ("CERTIFICATE", der) =>
        try factory.generateCertificate(java.io.ByteArrayInputStream(der)).asInstanceOf[X509Certificate]
        catch case e: GeneralSecurityException => throw GeneralSecurityException(s"$path: invalid certificate: ${e.getMessage}", e)
    if certs.isEmpty then throw GeneralSecurityException(s"$path: no certificate (BEGIN CERTIFICATE)")
    certs

  private val KeyAlgorithms = Seq("RSA", "EC", "EdDSA")

  private def readKey(path: Path): PrivateKey =
    val all = blocks(path)
    val der = all.collectFirst { case ("PRIVATE KEY", der) => der }.getOrElse:
      val labels = all.map(_._1)
      if labels.contains("ENCRYPTED PRIVATE KEY") then
        throw GeneralSecurityException(s"$path: encrypted keys are not supported")
      else if labels.exists(_.endsWith(" PRIVATE KEY")) then
        throw GeneralSecurityException(
          s"$path: only PKCS#8 keys (BEGIN PRIVATE KEY) are supported, convert it with `openssl pkcs8 -topk8 -nocrypt`"
        )
      else throw GeneralSecurityException(s"$path: no private key (BEGIN PRIVATE KEY)")
    val spec = PKCS8EncodedKeySpec(der)
    KeyAlgorithms.iterator
      .flatMap: algorithm =>
        try Some(KeyFactory.getInstance(algorithm).generatePrivate(spec))
        catch case _: InvalidKeySpecException => None
      .nextOption()
      .getOrElse:
        throw GeneralSecurityException(s"$path: unsupported key, only RSA, EC and EdDSA keys are supported")

  /** Check that `key` belongs to `cert`, by signing with the key. */
  private def checkMatch(key: PrivateKey, cert: X509Certificate, identity: Tls.Identity): Unit =
    val algorithm = key.getAlgorithm match
      case "RSA" => "SHA256withRSA"
      case "EC" => "SHA256withECDSA"
      case _ => "EdDSA" // also Ed25519 and Ed448
    val data = Array.fill[Byte](32)(42)
    val matches =
      try
        val signer = Signature.getInstance(algorithm)
        signer.initSign(key)
        signer.update(data)
        val signature = signer.sign()
        val verifier = Signature.getInstance(algorithm)
        verifier.initVerify(cert.getPublicKey)
        verifier.update(data)
        verifier.verify(signature)
      catch case _: GeneralSecurityException => false // e.g. a key of another type
    if !matches then
      throw GeneralSecurityException(s"the key in ${identity.key} doesn't match the certificate in ${identity.cert}")

  // --- reloading -------------------------------------------------------------

  /** Watches the directories of the files, and calls `reload` after changes.
    * A failed reload is logged, and keeps the previous credentials.
    */
  private final class Watcher(files: Tls.Files)(reload: () => Unit) extends AutoCloseable:
    private val paths =
      (files.identities.flatMap(i => Seq(i.key, i.cert)) ++ files.clientCas).map(_.toAbsolutePath)
    private val service = FileSystems.getDefault.newWatchService()
    try
      // not the files themselves: Kubernetes swaps a symbolic link to their
      // directory, which is a change in the directory of the link
      for dir <- paths.map(_.getParent).distinct do dir.register(service, ENTRY_CREATE, ENTRY_MODIFY)
    catch
      case NonFatal(e) =>
        service.close()
        throw e
    Thread.ofVirtual().name("httpd-tls-watcher").start(() => run())

    private def run(): Unit =
      try
        while true do
          reset(service.take())
          var next = service.poll(SettleMillis, TimeUnit.MILLISECONDS)
          while next != null do
            reset(next)
            next = service.poll(SettleMillis, TimeUnit.MILLISECONDS)
          try
            reload()
            log.log(Level.INFO, s"reloaded TLS credentials: ${files.identities.map(_.cert).mkString(", ")}")
          catch
            case NonFatal(e) =>
              log.log(Level.WARNING, s"reloading TLS credentials failed, keeping the previous ones: ${e.getMessage}")
      catch
        case _: ClosedWatchServiceException => ()
        case _: InterruptedException => ()

    /** Discard the events of `key`: any event is a reason to reload (even an
      * overflow, which means events were lost).
      */
    private def reset(key: WatchKey): Unit =
      key.pollEvents()
      key.reset()

    def close(): Unit = service.close()

  private final class ReloadableKeyManager(initial: X509ExtendedKeyManager) extends X509ExtendedKeyManager:
    private val current = AtomicReference(initial)
    def set(km: X509ExtendedKeyManager): Unit = current.set(km)

    def chooseClientAlias(keyType: Array[String], issuers: Array[Principal], socket: Socket): String =
      current.get.chooseClientAlias(keyType, issuers, socket)
    def chooseServerAlias(keyType: String, issuers: Array[Principal], socket: Socket): String =
      current.get.chooseServerAlias(keyType, issuers, socket)
    def getCertificateChain(alias: String): Array[X509Certificate] = current.get.getCertificateChain(alias)
    def getClientAliases(keyType: String, issuers: Array[Principal]): Array[String] =
      current.get.getClientAliases(keyType, issuers)
    def getServerAliases(keyType: String, issuers: Array[Principal]): Array[String] =
      current.get.getServerAliases(keyType, issuers)
    def getPrivateKey(alias: String): PrivateKey = current.get.getPrivateKey(alias)
    override def chooseEngineClientAlias(keyType: Array[String], issuers: Array[Principal], engine: SSLEngine): String =
      current.get.chooseEngineClientAlias(keyType, issuers, engine)
    override def chooseEngineServerAlias(keyType: String, issuers: Array[Principal], engine: SSLEngine): String =
      current.get.chooseEngineServerAlias(keyType, issuers, engine)

  private final class ReloadableTrustManager(initial: X509ExtendedTrustManager) extends X509ExtendedTrustManager:
    private val current = AtomicReference(initial)
    def set(tm: X509ExtendedTrustManager): Unit = current.set(tm)

    def getAcceptedIssuers: Array[X509Certificate] = current.get.getAcceptedIssuers
    def checkClientTrusted(chain: Array[X509Certificate], authType: String): Unit =
      current.get.checkClientTrusted(chain, authType)
    def checkServerTrusted(chain: Array[X509Certificate], authType: String): Unit =
      current.get.checkServerTrusted(chain, authType)
    def checkClientTrusted(chain: Array[X509Certificate], authType: String, socket: Socket): Unit =
      current.get.checkClientTrusted(chain, authType, socket)
    def checkServerTrusted(chain: Array[X509Certificate], authType: String, socket: Socket): Unit =
      current.get.checkServerTrusted(chain, authType, socket)
    def checkClientTrusted(chain: Array[X509Certificate], authType: String, engine: SSLEngine): Unit =
      current.get.checkClientTrusted(chain, authType, engine)
    def checkServerTrusted(chain: Array[X509Certificate], authType: String, engine: SSLEngine): Unit =
      current.get.checkServerTrusted(chain, authType, engine)
