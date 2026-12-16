package com.tailscale.ipn

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import java.io.File
import java.net.URL
import java.security.MessageDigest
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.*
import org.json.JSONArray

private const val repo = "minxiangnan/tailscale-android"
private const val apkName = "Monite-Link-release.apk"
private const val maxBytes = 200L * 1024 * 1024
private val hosts =
    setOf(
        "api.github.com",
        "github.com",
        "release-assets.githubusercontent.com",
        "objects.githubusercontent.com",
    )

private data class Release(val code: Int, val notes: String, val size: Long, val hash: String) {
  val url
    get() = "https://github.com/$repo/releases/download/monite-$code/$apkName"
}

private suspend fun <T> fetch(url: String, read: suspend (HttpsURLConnection) -> T): T {
  var target = URL(url)
  repeat(5) {
    currentCoroutineContext().ensureActive()
    require(
        target.protocol == "https" &&
            target.host in hosts &&
            target.userInfo == null &&
            target.port in listOf(-1, 443)
    )
    val connection = target.openConnection() as HttpsURLConnection
    try {
      connection.instanceFollowRedirects = false
      connection.connectTimeout = 8000
      connection.readTimeout = 20000
      connection.setRequestProperty("User-Agent", "Monite-Link/${BuildConfig.VERSION_CODE}")
      when (connection.responseCode) {
        200 -> return read(connection)
        301,
        302,
        303,
        307,
        308 -> target = URL(target, requireNotNull(connection.getHeaderField("Location")))
        else -> error("HTTP ${connection.responseCode}")
      }
    } finally {
      connection.disconnect()
    }
  }
  error("Too many redirects")
}

private suspend fun checkRelease(): Release? =
    fetch("https://api.github.com/repos/$repo/releases?per_page=30") { response ->
      val releases = JSONArray(response.inputStream.bufferedReader().use { it.readText() })
      var candidate: Release? = null
      for (i in 0 until releases.length()) {
        val entry = releases.getJSONObject(i)
        val code =
            releaseCode(
                entry.optString("tag_name"),
                entry.getBoolean("draft"),
                entry.getBoolean("prerelease"),
                candidate?.code ?: BuildConfig.VERSION_CODE,
            ) ?: continue
        val assets = entry.getJSONArray("assets")
        for (j in 0 until assets.length()) {
          val asset = assets.getJSONObject(j)
          if (asset.optString("name") != apkName || asset.optString("state") != "uploaded") continue
          val hash = asset.getString("digest")
          require(hash.matches(Regex("sha256:[0-9a-f]{64}")))
          val size = asset.getLong("size")
          require(size in 1..maxBytes)
          candidate =
              Release(code, entry.optString("body", "").take(1200), size, hash.substringAfter(':'))
        }
      }
      candidate
    }

@Suppress("DEPRECATION")
private fun verifyApk(context: Context, file: File, release: Release) {
  val pm = context.packageManager
  val current = pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES)
  val next = requireNotNull(pm.getPackageArchiveInfo(file.path, PackageManager.GET_SIGNATURES))
  require(next.packageName == current.packageName)
  require(
      PackageInfoCompat.getLongVersionCode(next) == release.code.toLong() &&
          release.code > BuildConfig.VERSION_CODE
  )
  val signatures = requireNotNull(current.signatures)
  require(signatures.isNotEmpty() && signatures.toSet() == next.signatures?.toSet())
}

private suspend fun download(context: Context, release: Release, progress: (Float) -> Unit): File {
  val dir = File(context.cacheDir, "verified-updates").apply { mkdirs() }
  val file = File.createTempFile("update-", ".apk", dir)
  try {
    val digest = MessageDigest.getInstance("SHA-256")
    var count = 0L
    fetch(release.url) { response ->
      response.inputStream.use { input ->
        file.outputStream().buffered().use { output ->
          val buffer = ByteArray(65536)
          while (true) {
            currentCoroutineContext().ensureActive()
            val n = input.read(buffer)
            if (n < 0) break
            count += n
            require(count <= release.size)
            digest.update(buffer, 0, n)
            output.write(buffer, 0, n)
            progress(count.toFloat() / release.size)
          }
        }
      }
    }
    require(
        count == release.size &&
            digest.digest().joinToString("") { "%02x".format(it) } == release.hash
    )
    verifyApk(context, file, release)
    return file
  } catch (e: Exception) {
    file.delete()
    throw e
  }
}

@Composable
internal fun ReleaseUpdates(deferPrompt: Boolean) {
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  val prefs = remember { context.getSharedPreferences("release-check", Context.MODE_PRIVATE) }
  var release by remember { mutableStateOf<Release?>(null) }
  var busy by remember { mutableStateOf(false) }
  var message by remember { mutableIntStateOf(0) }
  var progress by remember { mutableFloatStateOf(0f) }
  var transfer by remember { mutableStateOf<Job?>(null) }
  var verified by remember { mutableStateOf<File?>(null) }
  fun install() {
    val file = verified ?: return
    try {
      check(file.isFile && context.packageManager.canRequestPackageInstalls())
      val uri = FileProvider.getUriForFile(context, "${context.packageName}.updates", file)
      context.startActivity(
          Intent(Intent.ACTION_VIEW)
              .setDataAndType(uri, "application/vnd.android.package-archive")
              .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
      )
      release = null
    } catch (_: Exception) {
      message = R.string.ml_install_failed
    }
  }
  val permission =
      rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        install()
      }
  suspend fun checkUpdates(manual: Boolean) {
    if (busy || transfer != null || release != null) return
    val now = System.currentTimeMillis()
    if (!manual && now - prefs.getLong("checked", 0) in 0L until 6 * 3600000L) return
    busy = true
    try {
      val latest =
          withContext(Dispatchers.IO) {
            File(context.cacheDir, "verified-updates")
                .listFiles()
                ?.filter { now - it.lastModified() > 86400000L }
                ?.forEach { it.delete() }
            checkRelease()
          }
      prefs.edit().putLong("checked", now).apply()
      release = latest
      if (manual && latest == null) message = R.string.ml_current
    } catch (e: CancellationException) {
      throw e
    } catch (_: Exception) {
      if (manual) message = R.string.ml_check_failed
    } finally {
      busy = false
    }
  }
  LaunchedEffect(Unit) { checkUpdates(false) }
  TextButton(
      enabled = !busy && transfer == null,
      onClick = { scope.launch { checkUpdates(true) } },
  ) {
    Text(stringResource(if (busy) R.string.ml_checking else R.string.ml_update_check))
  }
  if (deferPrompt) return
  if (message != 0) {
    val current = message == R.string.ml_current
    fun closeMessage() {
      message = 0
      release = null
    }
    LinkPrompt(
        symbol = if (current) PromptSymbol.Success else PromptSymbol.Error,
        title = stringResource(if (current) R.string.ml_current else R.string.ml_update_error),
        body =
            if (current) stringResource(R.string.ml_build, BuildConfig.VERSION_CODE)
            else stringResource(message),
        action = stringResource(R.string.ml_done),
        onDismiss = ::closeMessage,
        onAction = ::closeMessage,
    )
    return
  }
  val version = release ?: return
  val downloading = transfer != null
  LinkPrompt(
      symbol = PromptSymbol.Update,
      title = stringResource(if (downloading) R.string.ml_downloading else R.string.ml_available),
      body =
          stringResource(R.string.ml_release_info, version.code, (version.size + 999999) / 1000000),
      notes = version.notes,
      progress = if (downloading) progress else null,
      action = stringResource(R.string.ml_update),
      secondary =
          stringResource(if (downloading) R.string.ml_cancel_download else R.string.ml_later),
      onDismiss = {
        transfer?.cancel()
        release = null
      },
      onAction = {
        if (transfer == null) {
          progress = 0f
          transfer = scope.launch {
            try {
              verified =
                  withContext(Dispatchers.IO) { download(context, version) { progress = it } }
              if (context.packageManager.canRequestPackageInstalls()) install()
              else
                  permission.launch(
                      Intent(
                          Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                          Uri.parse("package:${context.packageName}"),
                      )
                  )
            } catch (e: CancellationException) {
              throw e
            } catch (_: Exception) {
              message = R.string.ml_install_failed
            } finally {
              transfer = null
            }
          }
        }
      },
  )
}
