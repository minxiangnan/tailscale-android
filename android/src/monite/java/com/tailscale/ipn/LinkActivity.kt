package com.tailscale.ipn

import android.Manifest
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.NotificationManagerCompat
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first

class LinkActivity : ComponentActivity() {
  companion object {
    internal const val CONFIRM_STOP = "top.monite.link.CONFIRM_STOP"
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    if (intent.action == CONFIRM_STOP) Sharing.requestStop()
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    if (savedInstanceState == null && intent.action == CONFIRM_STOP) Sharing.requestStop()
    enableEdgeToEdge()
    setContent {
      val colors =
          if (isSystemInDarkTheme())
              darkColorScheme(
                  background = Color.Black,
                  surface = Color(0xFF1C1C1E),
                  primary = Color(0xFF76B9FF),
                  surfaceVariant = Color(0xFF323236),
                  onSurfaceVariant = Color(0xFFBEBEC5),
                  onPrimary = Color(0xFF002A55),
                  error = Color(0xFFFF7470),
                  onError = Color.Black,
              )
          else
              lightColorScheme(
                  background = Color(0xFFF2F2F7),
                  surface = Color.White,
                  primary = Color(0xFF0066D6),
                  surfaceVariant = Color(0xFFECECF1),
                  onSurfaceVariant = Color(0xFF60616B),
                  onSurface = Color(0xFF17171A),
                  error = Color(0xFFC42B26),
              )
      MaterialTheme(colorScheme = colors) {
        Surface(Modifier.fillMaxSize(), color = colors.background) { Screen() }
      }
    }
  }

  @Composable
  private fun Screen() {
    val running by Sharing.running.collectAsState()
    val paired by Sharing.paired.collectAsState()
    val status by Sharing.state.collectAsState()
    val number by Sharing.deviceNumber.collectAsState()
    var requesting by rememberSaveable { mutableStateOf(false) }
    val stopping by Sharing.stopRequested.collectAsState()
    val vpn =
        rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
          requesting = false
          if (it.resultCode == RESULT_OK) Sharing.start()
          else Sharing.state.value = R.string.ml_permission
        }
    fun requestVpn() {
      val request = VpnService.prepare(this)
      if (request == null) {
        requesting = false
        Sharing.start()
      } else vpn.launch(request)
    }
    val notifications =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
          if (it) requestVpn()
          else {
            requesting = false
            Sharing.state.value = R.string.ml_permission
          }
        }
    fun begin() {
      requesting = true
      Sharing.state.value = 0
      if (NotificationManagerCompat.from(this@LinkActivity).areNotificationsEnabled())
          requestVpn()
      else if (Build.VERSION.SDK_INT >= 33)
          notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
      else {
        requesting = false
        Sharing.state.value = R.string.ml_permission
      }
    }
    LaunchedEffect(paired, number) { if (number == null) Sharing.loadDeviceCode() }
    var autoStarted by rememberSaveable { mutableStateOf(false) }
    val userStopped by Sharing.userStopped.collectAsState()
    LaunchedEffect(number, userStopped) {
      if (number == null || userStopped || autoStarted) return@LaunchedEffect
      if (Sharing.running.value || requesting) return@LaunchedEffect
      autoStarted = true
      repeat(3) {
        begin()
        snapshotFlow { running to requesting }.first { (sharing, asking) -> sharing || !asking }
        if (Sharing.running.value || Sharing.userStopped.value) return@LaunchedEffect
        if (Sharing.state.value == R.string.ml_permission) return@LaunchedEffect
        delay(5000)
      }
    }
    val active = running && status == R.string.ml_active
    Column(
        Modifier.safeDrawingPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
      Column(
          Modifier.widthIn(max = 480.dp).fillMaxWidth(),
          verticalArrangement = Arrangement.spacedBy(16.dp),
      ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
          Image(
              painterResource(R.drawable.link_icon),
              null,
              Modifier.size(36.dp).clip(RoundedCornerShape(9.dp)),
          )
          Text(
              "Monite Link",
              Modifier.weight(1f),
              fontSize = 20.sp,
              fontWeight = FontWeight.SemiBold,
              letterSpacing = (-0.5).sp,
          )
          ReleaseUpdates(deferPrompt = stopping || requesting)
        }
        DashboardMetrics(number, active)
        SharingControl(running, requesting, status, number != null, ::begin)
        if (!running && status != 0)
            Text(stringResource(status), color = MaterialTheme.colorScheme.error)
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
          if (!paired && status == 0) Detail(R.string.ml_hint)
          Detail(R.string.ml_disclosure)
        }
        TextButton(
            modifier = Modifier.align(Alignment.CenterHorizontally),
            onClick = {
              runCatching { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
            },
        ) {
          Text(stringResource(R.string.ml_battery))
        }
      }
    }
    if (stopping && running) {
      LinkPrompt(
          symbol = PromptSymbol.Stop,
          title = stringResource(R.string.ml_stop_title),
          body = stringResource(R.string.ml_stop_detail),
          action = stringResource(R.string.ml_confirm_stop),
          secondary = stringResource(R.string.ml_keep_sharing),
          onDismiss = Sharing::dismissStop,
          onAction = Sharing::confirmStop,
      )
    }
  }
}

@Composable
internal fun Detail(label: Int) {
  Text(
      stringResource(label),
      color = MaterialTheme.colorScheme.onSurfaceVariant,
      fontSize = 14.sp,
      lineHeight = 20.sp,
  )
}
