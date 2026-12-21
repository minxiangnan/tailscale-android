package com.tailscale.ipn

import android.app.ActivityManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.SystemClock
import android.telephony.TelephonyManager
import androidx.core.app.NotificationCompat
import com.tailscale.ipn.ui.localapi.Client
import com.tailscale.ipn.ui.model.Ipn
import com.tailscale.ipn.ui.notifier.Notifier
import com.tailscale.ipn.ui.util.set
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.json.JSONObject

internal object Sharing {
  private val app
    get() = App.get()

  private val cm
    get() = requireNotNull(app.getSystemService(ConnectivityManager::class.java))

  private val storage
    get() = app.getEncryptedPrefs()

  private val client by lazy { Client(app.applicationScope) }
  val paired = MutableStateFlow(storage.getBoolean("paired", false))
  val deviceNumber = MutableStateFlow<String?>(null)
  val userStopped = MutableStateFlow(storage.getBoolean("userStopped", false))

  suspend fun loadDeviceCode() =
      withContext(Dispatchers.IO) {
        try {
          val current = LinkApi.deviceCode()
          val previous = storage.getString("deviceNumber", null)
          if (previous != null && previous != current) {
            storage.edit().remove("paired").remove("deviceNumber").apply()
            paired.value = false
          }
          storage.edit().putString("deviceNumber", current).apply()
          deviceNumber.value = current
        } catch (e: java.security.GeneralSecurityException) {
          state.value = R.string.ml_key_error
        }
      }

  private fun rememberNumber(response: JSONObject) {
    val value = response.optString("number")
    if (!Regex("[0-9]{6}|[0-9A-F]{12}").matches(value)) return
    deviceNumber.value = value
  }

  val state = MutableStateFlow(0)
  val running = MutableStateFlow(false)
  private val _stopRequested = MutableStateFlow(false)
  val stopRequested = _stopRequested.asStateFlow()

  fun requestStop() {
    if (running.value && state.value != 0 && job?.isActive == true) _stopRequested.value = true
  }

  fun dismissStop() {
    _stopRequested.value = false
  }

  fun confirmStop() {
    if (_stopRequested.compareAndSet(true, false) && running.value) stop()
  }

  val network = MutableStateFlow("")
  val address = MutableStateFlow<String?>(null)

  private fun currentAddress(): String? =
      moniteAddress(
          app.getAppScopedViewModel().vpnActive.value,
          Notifier.state.value == Ipn.State.Running,
          Notifier.netmap.value?.SelfNode?.Addresses,
      )

  private suspend fun join(code: String) =
      withTimeout(60_000L) {
        withTimeout(10_000L) {
          while (selectedNetwork() == null) {
            state.value = R.string.ml_wait
            delay(250)
          }
        }
        state.value = R.string.ml_connecting
        check(cm.bindProcessToNetwork(requireNotNull(selectedNetwork())))
        if (!paired.value) register(code)
        ensureActive()
        app.startVPN()
        combine(app.getAppScopedViewModel().vpnActive, Notifier.state, Notifier.netmap) {
                vpn,
                engine,
                map ->
              moniteAddress(vpn, engine == Ipn.State.Running, map?.SelfNode?.Addresses)
            }
            .filterNotNull()
            .first()
      }

  val bytes = MutableStateFlow(0L)
  val since = MutableStateFlow(0L)
  val mode = MutableStateFlow(Mode.valueOf(storage.getString("networkMode", Mode.AUTO.name)!!))
  val remoteGrant = MutableStateFlow<String?>(null)
  val diagnostics = MutableStateFlow(false)
  val remoteMode = MutableStateFlow(false)

  @Synchronized
  fun allowRemote(allow: Boolean) {
    remoteGrant.value = if (allow) UUID.randomUUID().toString() else null
    if (!allow && remoteMode.value) applyMode(localMode(), false)
  }

  private fun localMode() = Mode.valueOf(storage.getString("networkMode", Mode.AUTO.name)!!)

  private fun deviceInfo(wifi: Boolean, mobile: Boolean, elapsed: Long?): JSONObject {
    val battery = app.getSystemService(BatteryManager::class.java)
    val percent = battery?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
    val memory = ActivityManager.MemoryInfo()
    app.getSystemService(ActivityManager::class.java)?.getMemoryInfo(memory)
    return JSONObject()
        .put("model", "${Build.MANUFACTURER} ${Build.MODEL}".take(100))
        .put("android", Build.VERSION.RELEASE.take(40))
        .put("version", BuildConfig.VERSION_NAME.take(100))
        .put("battery", percent?.takeIf { it in 0..100 } ?: JSONObject.NULL)
        .put("charging", battery?.isCharging ?: JSONObject.NULL)
        .put("memory_bytes", memory.availMem)
        .put("free_bytes", app.filesDir.usableSpace)
        .put("wifi", wifi)
        .put("mobile", mobile)
        .put("request_ms", elapsed ?: JSONObject.NULL)
  }

  private suspend fun reportStatus() {
    var previous: Network? = null
    var elapsed: Long? = null
    while (currentCoroutineContext().isActive) {
      val wifi = NetworkChangeCallback.availableNetwork(NetworkCapabilities.TRANSPORT_WIFI)
      val mobile = NetworkChangeCallback.availableNetwork(NetworkCapabilities.TRANSPORT_CELLULAR)
      val selected = selectedNetwork()
      val grant = remoteGrant.value
      val via = selected ?: if (grant != null || diagnostics.value) wifi ?: mobile else null
      if (via != null && paired.value) {
        val transport =
            when {
              selected == null || !sharingActive || selected != cm.boundNetworkForProcess ->
                  JSONObject.NULL
              selected == wifi -> Mode.WIFI.name
              selected == mobile -> Mode.MOBILE.name
              else -> JSONObject.NULL
            }
        val data =
            if (diagnostics.value)
                deviceInfo(wifi != null, mobile != null, elapsed.takeIf { previous == via })
            else JSONObject.NULL
        val payload =
            JSONObject()
                .put("mode", mode.value.name)
                .put("waiting", selected == null)
                .put("transport", transport)
                .put("grant", grant ?: JSONObject.NULL)
                .put("info", data)
        try {
          val response = LinkApi.status(via, payload)
          currentCoroutineContext().ensureActive()
          elapsed = response.getLong("elapsed")
          previous = via
          val requested = Mode.entries.find { it.name == response.optString("requested") }
          if (requested != null && grant != null)
              synchronized(this) {
                if (grant == remoteGrant.value && running.value) applyMode(requested, true)
              }
        } catch (e: IOException) {
          elapsed = null
        }
      }
      delay(5000)
    }
  }

  @Volatile private var sharingActive = false

  private fun closeFlows() {
    app.getLibtailscaleApp().setShareActive(false)
    sharingActive = false
  }

  @Synchronized
  fun choose(value: Mode) {
    remoteGrant.value = null
    storage.edit().putString("networkMode", value.name).apply()
    applyMode(value, false)
  }

  private fun applyMode(value: Mode, remote: Boolean) {
    remoteMode.value = remote
    if (mode.value == value) return
    mode.value = value
    if (running.value) {
      closeFlows()
      updateNetworkMode()
      state.value = R.string.ml_wait
    }
  }

  @Volatile private var job: Job? = null
  private val reconnect = java.util.concurrent.atomic.AtomicBoolean(false)

  fun refresh() {
    if (!running.value || !paired.value || job?.isActive != true) return
    if (reconnect.compareAndSet(false, true)) state.value = R.string.ml_reconnect
  }

  private var mobileRequest: ConnectivityManager.NetworkCallback? = null

  @Synchronized
  private fun updateNetworkMode() {
    NetworkChangeCallback.setShareMode(if (running.value) mode.value else null, app.dns)
    if (mode.value == Mode.MOBILE && running.value) {
      if (mobileRequest == null) {
        val request =
            android.net.NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
                .build()
        val callback = object : ConnectivityManager.NetworkCallback() {}
        runCatching {
          cm.requestNetwork(request, callback)
          mobileRequest = callback
        }
      }
    } else {
      mobileRequest?.let { runCatching { cm.unregisterNetworkCallback(it) } }
      mobileRequest = null
    }
  }

  private fun selectedNetwork() = NetworkChangeCallback.cachedDefaultNetwork

  private fun routes(enabled: Boolean) =
      Ipn.MaskedPrefs().apply {
        AdvertiseRoutes = if (enabled) listOf("0.0.0.0/0", "::/0") else emptyList()
      }

  private suspend fun <T> await(op: ((Result<T>) -> Unit) -> Unit): T =
      withTimeout(15000) {
        val result = CompletableDeferred<Result<T>>()
        op { result.complete(it) }
        result.await().getOrThrow()
      }

  private suspend fun register(code: String) {
    Notifier.browseToURL.set(null)
    val prefs =
        routes(false).apply {
          ControlURL = CONTROL
          Hostname = LinkApi.hostname()
          LoggedOut = false
          CorpDNS = false
        }
    val saved = await<Ipn.Prefs> { client.editPrefs(prefs, it) }
    saved.WantRunning = true
    saved.HostName = prefs.Hostname!!
    await<Unit> { client.start(Ipn.Options(UpdatePrefs = saved), it) }
    await<Unit> { client.startLoginInteractive(it) }
    val url =
        withTimeout(40000) {
          Notifier.browseToURL.filterNotNull().first { it.startsWith("$CONTROL/register/") }
        }
    val id = requireNotNull(Uri.parse(url).lastPathSegment)
    val response =
        try {
          LinkApi.activate(code, id)
        } catch (e: java.io.IOException) {
          if (e is Rejected) throw e
          delay(1500)
          LinkApi.activate(code, id)
        }
    rememberNumber(response)
    storage.edit().putBoolean("paired", true).commit()
    paired.value = true
  }

  private fun notification(): android.app.Notification {
    val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    val stop =
        Intent(app, LinkActivity::class.java).apply {
          action = LinkActivity.CONFIRM_STOP
          addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
    return NotificationCompat.Builder(app, UninitializedApp.STATUS_CHANNEL_ID)
        .setContentTitle(
            if (remoteGrant.value != null || diagnostics.value)
                app.getString(R.string.ml_managed_notice)
            else "Monite Link"
        )
        .setSmallIcon(R.drawable.ic_notification)
        .setContentText(
            app.getString(state.value.takeIf { it != 0 } ?: R.string.ml_connecting) +
                " · " +
                app.resources.getStringArray(R.array.ml_modes)[mode.value.ordinal]
        )
        .setContentIntent(
            PendingIntent.getActivity(app, 1, Intent(app, LinkActivity::class.java), flags)
        )
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .addAction(
            0,
            app.getString(R.string.ml_stop),
            PendingIntent.getActivity(app, 2, stop, flags),
        )
        .build()
  }

  fun start() {
    val code = deviceNumber.value ?: return
    if (job?.isCompleted == false) return

    storage.edit().putBoolean("userStopped", false).apply()
    userStopped.value = false
    dismissStop()
    reconnect.set(false)
    state.value = R.string.ml_connecting
    running.value = true
    since.value = 0
    shareNotification = ::notification
    stopShare = ::stop
    app.startForegroundForLogin()
    job =
        app.applicationScope.launch(Dispatchers.IO) {
          var reporter: Job? = null
          try {
            updateNetworkMode()
            address.value = join(code)
            ensureActive()
            state.value = R.string.ml_joined
            since.value = SystemClock.elapsedRealtime()
            reporter = launch { reportStatus() }
            var offlineSince: Long? = null
            var last: Network? = null
            var next = 0L
            while (isActive) {
              if (reconnect.getAndSet(false)) {
                closeFlows()
                await<Ipn.Prefs> { client.editPrefs(routes(false), it) }
                runCatching { LinkApi.beat(false, "") }
                ensureActive()
                updateNetworkMode()
                last = null
                next = 0L
              }
              val n = selectedNetwork()
              val ip = if (n == null) null else currentAddress()
              address.value = ip
              if (n == null || ip == null) {
                val now = SystemClock.elapsedRealtime()
                if (offlineSince == null) offlineSince = now
                if (now - offlineSince >= 30_000L) throw IOException("Mesh disconnected")
                state.value = if (n == null) R.string.ml_wait else R.string.ml_reconnect
                if (last != null) {
                  closeFlows()
                  await<Ipn.Prefs> { client.editPrefs(routes(false), it) }
                  runCatching { LinkApi.beat(false, "") }
                }
                last = null
              } else if (
                  n != last ||
                      !sharingActive ||
                      SystemClock.elapsedRealtime() >= next ||
                      state.value == R.string.ml_wait
              ) {
                offlineSince = null
                if (last != null && (last != n || state.value == R.string.ml_wait)) {
                  closeFlows()
                  state.value = R.string.ml_connecting
                  await<Ipn.Prefs> { client.editPrefs(routes(false), it) }
                  runCatching { LinkApi.beat(false, "") }
                }
                check(cm.bindProcessToNetwork(n))
                network.value =
                    if (
                        cm.getNetworkCapabilities(n)
                            ?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
                    )
                        "Wi-Fi"
                    else
                        "Cellular " +
                            app.getSystemService(TelephonyManager::class.java)
                                ?.networkOperatorName
                                ?.take(45)
                                .orEmpty()
                if (last != n || !sharingActive) {
                  await<Ipn.Prefs> { client.editPrefs(routes(true), it) }
                  ensureActive()
                  if (n != selectedNetwork() || currentAddress() != ip) continue
                  app.getLibtailscaleApp().setShareActive(true)
                  sharingActive = true
                }
                last = n
                try {
                  val active =
                      Notifier.state.value == Ipn.State.Running &&
                          app.getAppScopedViewModel().vpnActive.value
                  val result = LinkApi.beat(active, network.value)
                  ensureActive()
                  if (reconnect.get() || n != selectedNetwork() || currentAddress() != ip) continue
                  rememberNumber(result)
                  bytes.value = result.optLong("bytes", bytes.value)
                  state.value =
                      when (result.getString("status")) {
                        "active" -> {
                          if (since.value == 0L) since.value = SystemClock.elapsedRealtime()
                          R.string.ml_active
                        }
                        "disabled" -> R.string.ml_disabled
                        else -> R.string.ml_joined
                      }
                } catch (e: java.io.IOException) {
                  if (e is Rejected && e.status == 403 && e.endpoint == "heartbeat") {
                    storage.edit().remove("paired").apply()
                    paired.value = false
                    runCatching { await<String> { client.logout(it) } }
                    closeFlows()
                    register(code)
                    app.startVPN()
                  } else if (e is Rejected) {
                    throw e
                  }
                  state.value = R.string.ml_exit_error
                }
                next =
                    SystemClock.elapsedRealtime() +
                        if (state.value == R.string.ml_active) 10000 else 3000
              }
              app.getSystemService(NotificationManager::class.java)
                  ?.notify(UninitializedApp.STATUS_NOTIFICATION_ID, notification())
              delay(1000)
            }
          } catch (e: Rejected) {
            state.value = e.reason
          } catch (e: CancellationException) {
            state.value =
                when {
                  e !is TimeoutCancellationException -> 0
                  selectedNetwork() == null -> R.string.ml_offline
                  else -> R.string.ml_timeout
                }
          } catch (e: Exception) {
            state.value = R.string.ml_error
          } finally {
            withContext(NonCancellable) {
              dismissStop()
              address.value = null
              closeFlows()
              remoteGrant.value = null
              diagnostics.value = false
              reporter?.cancelAndJoin()
              stopShare = null
              runCatching {
                await<Ipn.Prefs> {
                  client.editPrefs(routes(false).apply { WantRunning = false }, it)
                }
              }
              app.stopService(Intent(app, IPNService::class.java))
              shareNotification = null
              cm.bindProcessToNetwork(null)
              if (paired.value && since.value != 0L) runCatching { LinkApi.beat(false, "") }
              running.value = false
              remoteMode.value = false
              mode.value = localMode()
              updateNetworkMode()
            }
          }
        }
  }

  private fun stop() {
    storage.edit().putBoolean("userStopped", true).apply()
    userStopped.value = true
    dismissStop()
    reconnect.set(false)
    remoteGrant.value = null
    diagnostics.value = false
    address.value = null
    job?.cancel()
    closeFlows()
    client.editPrefs(routes(false).apply { WantRunning = false }) {}
    state.value = 0
  }

  fun unpair() {
    if (running.value || job?.isCompleted == false) return
    job =
        app.applicationScope.launch(Dispatchers.IO) {
          runCatching { LinkApi.unpair() }
          runCatching { await<String> { client.logout(it) } }
          LinkApi.forget()
          storage.edit().remove("paired").remove("deviceNumber").commit()
          deviceNumber.value = null
          paired.value = false
          state.value = 0
          bytes.value = 0
        }
  }
}
