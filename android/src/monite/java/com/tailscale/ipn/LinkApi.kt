package com.tailscale.ipn

import android.net.Network
import android.os.SystemClock
import android.provider.Settings
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.io.IOException
import java.net.URL
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import javax.net.ssl.HttpsURLConnection
import org.json.JSONObject

internal const val CONTROL = "https://ts.monite.top:9443"

internal class Rejected(val status: Int, val endpoint: String) : IOException() {
  val reason: Int
    get() =
        when (status) {
          429 -> R.string.ml_rate_limit
          409 -> R.string.ml_conflict
          401 -> R.string.ml_identity_error
          410 -> R.string.ml_revoked
          403 -> if (endpoint == "activate") R.string.ml_denied else R.string.ml_identity_error
          422 -> R.string.ml_bad_request
          else -> R.string.ml_service_error
        }
}

internal object LinkApi {
  private const val alias = "monite-link"
  private val keys by lazy { KeyStore.getInstance("AndroidKeyStore").apply { load(null) } }

  fun forget() {
    keys.deleteEntry(alias)
  }

  @Synchronized
  private fun publicKey(): ByteArray {
    if (!keys.containsAlias(alias)) {
      val spec =
          KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
              .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
              .setDigests(KeyProperties.DIGEST_SHA256)
              .build()
      KeyPairGenerator.getInstance("EC", "AndroidKeyStore").apply {
        initialize(spec)
        generateKeyPair()
      }
    }
    return keys.getCertificate(alias).publicKey.encoded
  }

  private fun fingerprint() =
      MessageDigest.getInstance("SHA-256").digest(publicKey()).take(10).joinToString("") {
        "%02x".format(it)
      }

  fun hostname() = "ml-" + fingerprint()

  fun deviceCode(): String {
    val androidId =
        Settings.Secure.getString(App.get().contentResolver, Settings.Secure.ANDROID_ID)
    if (androidId.isNullOrBlank()) return fingerprint().take(12).uppercase()
    val digest =
        MessageDigest.getInstance("SHA-256")
            .digest("monite-link-device:$androidId".toByteArray())
            .take(10)
            .joinToString("") { "%02x".format(it) }
    return digest.take(12).uppercase()
  }

  private fun post(path: String, body: JSONObject, via: Network? = null): JSONObject {
    val url = URL("$CONTROL/api/device/$path")
    val connection = (via?.openConnection(url) ?: url.openConnection()) as HttpsURLConnection
    try {
      connection.instanceFollowRedirects = false
      connection.connectTimeout = 6000
      connection.readTimeout = 10000
      connection.requestMethod = "POST"
      connection.setRequestProperty("Content-Type", "application/json")
      connection.doOutput = true
      connection.outputStream.use { it.write(body.toString().toByteArray()) }
      val status = connection.responseCode
      if (status in 400..499) throw Rejected(status, path)
      return JSONObject(
          connection.inputStream.bufferedReader().use { it.readText() }.takeUnless { it == "null" }
              ?: "{}"
      )
    } finally {
      connection.disconnect()
    }
  }

  private fun sign(
      path: String,
      body: JSONObject,
      vararg fields: String,
      via: Network? = null,
  ): JSONObject {
    val nonce = post("challenge", JSONObject(), via).getString("nonce")
    val pub = publicKey()
    val sig =
        Signature.getInstance("SHA256withECDSA").run {
          initSign(keys.getKey(alias, null) as PrivateKey)
          update(listOf(nonce, path, *fields).joinToString("\n").toByteArray())
          sign()
        }
    body
        .put("nonce", nonce)
        .put("signature", Base64.encodeToString(sig, Base64.NO_WRAP))
        .put("public_key", Base64.encodeToString(pub, Base64.NO_WRAP))
    return post(path, body, via)
  }

  fun status(via: Network, report: JSONObject): JSONObject {
    val payload = report.toString()
    val started = SystemClock.elapsedRealtime()
    val result = sign("status", JSONObject().put("payload", payload), payload, via = via)
    return result.put("elapsed", SystemClock.elapsedRealtime() - started)
  }

  fun activate(code: String, id: String): JSONObject {
    val machine = App.get().getLibtailscaleApp().machinePublicKey()
    return sign(
        "activate",
        JSONObject().put("code", code).put("auth_id", id).put("machine", machine),
        code,
        id,
        machine,
    )
  }

  fun beat(sharing: Boolean, network: String) =
      sign(
          "heartbeat",
          JSONObject().put("sharing", sharing).put("network", network),
          if (sharing) "1" else "0",
          network,
      )

  fun unpair() = sign("unpair", JSONObject())
}
