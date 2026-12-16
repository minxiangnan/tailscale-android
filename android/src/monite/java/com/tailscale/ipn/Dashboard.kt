package com.tailscale.ipn

import android.net.NetworkCapabilities
import android.os.SystemClock
import android.text.format.DateUtils
import android.text.format.Formatter
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlin.math.sin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

private const val windowMs = 30_000L

private data class Point(val at: Long, val rate: LinkRate)

@Composable
internal fun DashboardMetrics(number: String?, active: Boolean) {
  val dark = isSystemInDarkTheme()
  val primary = MaterialTheme.colorScheme.primary
  val teal = if (dark) Color(0xFF5DE4C9) else Color(0xFF007865)
  Surface(shape = RoundedCornerShape(24.dp), modifier = Modifier.fillMaxWidth()) {
    Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
      Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
          Detail(R.string.ml_device_number)
          Text(
              number?.chunked(4)?.joinToString(" ") ?: "…",
              fontWeight = FontWeight.SemiBold,
              fontSize = 21.sp,
              letterSpacing = 0.6.sp,
          )
        }
        NetworkName(active)
      }
      HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)
      key(active) { Throughput(active, primary, teal) }
      HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)
      Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f)) {
          Detail(R.string.ml_connected)
          Timer(active)
        }
        Column(Modifier.weight(1f)) {
          val total by Sharing.bytes.collectAsState()
          Detail(R.string.ml_usage)
          Text(
              Formatter.formatShortFileSize(LocalContext.current, total),
              fontWeight = FontWeight.SemiBold,
          )
        }
      }
    }
  }
}

@Composable
private fun NetworkName(active: Boolean) {
  val owner = LocalLifecycleOwner.current
  val network by Sharing.network.collectAsState()
  var available by remember { mutableIntStateOf(R.string.ml_network_none) }
  LaunchedEffect(owner, active) {
    if (!active)
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
          while (isActive) {
            available =
                when {
                  NetworkChangeCallback.availableNetwork(NetworkCapabilities.TRANSPORT_WIFI) !=
                      null -> R.string.ml_wifi
                  NetworkChangeCallback.availableNetwork(NetworkCapabilities.TRANSPORT_CELLULAR) !=
                      null -> R.string.ml_mobile
                  else -> R.string.ml_network_none
                }
            delay(2000)
          }
        }
  }
  val label =
      if (!active) available else if (network == "Wi-Fi") R.string.ml_wifi else R.string.ml_mobile
  Text(
      stringResource(label),
      color = MaterialTheme.colorScheme.primary,
      fontWeight = FontWeight.Medium,
      fontSize = 14.sp,
  )
}

@Composable
private fun Timer(active: Boolean) {
  val since by Sharing.since.collectAsState()
  var elapsed by remember { mutableLongStateOf(0) }
  val owner = LocalLifecycleOwner.current
  LaunchedEffect(owner, active, since) {
    if (since == 0L) elapsed = 0
    if (active && since > 0)
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
          while (isActive) {
            elapsed = (SystemClock.elapsedRealtime() - since).coerceAtLeast(0) / 1000
            delay(1000)
          }
        }
  }
  Text(DateUtils.formatElapsedTime(elapsed), fontWeight = FontWeight.SemiBold)
}

@Composable
private fun Throughput(active: Boolean, down: Color, up: Color) {
  val owner = LocalLifecycleOwner.current
  var samples by remember { mutableStateOf(emptyList<Point>()) }
  LaunchedEffect(active, owner) {
    if (active)
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
          val core = App.get().getLibtailscaleApp()
          fun sample() =
              LinkSample(
                  SystemClock.elapsedRealtime(),
                  core.shareDownloadBytes(),
                  core.shareUploadBytes(),
              )
          var previous = sample()
          samples = listOf(Point(previous.timeMs, LinkRate()))
          while (isActive) {
            delay(1000)
            val next = sample()
            val point = Point(next.timeMs, next.rateSince(previous))
            samples = samples.dropWhile { it.at < next.timeMs - windowMs } + point
            previous = next
          }
        }
  }
  val latest = samples.lastOrNull()?.rate ?: LinkRate()
  Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
    Speed(R.string.ml_download, "↓", latest.download, down)
    Speed(R.string.ml_upload, "↑", latest.upload, up)
  }
  val lines = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = .14f)
  Canvas(Modifier.fillMaxWidth().height(66.dp)) {
    val h = size.height - 4.dp.toPx()
    for (row in 0..3) {
      val y = 2.dp.toPx() + h * row / 3
      drawLine(lines, Offset(0f, y), Offset(size.width, y), 1.dp.toPx())
    }
    if (samples.isEmpty()) return@Canvas
    val peak = samples.maxOf { maxOf(it.rate.upload, it.rate.download) }.coerceAtLeast(1)
    val end = samples.last().at
    fun plot(color: Color, value: (LinkRate) -> Long) {
      var previous: Offset? = null
      for (sample in samples) {
        val x = size.width * (1f - (end - sample.at).toFloat() / windowMs)
        val y = 2.dp.toPx() + h * (1f - value(sample.rate).toFloat() / peak)
        val point = Offset(x, y)
        previous?.let { drawLine(color, it, point, 2.dp.toPx(), StrokeCap.Round) }
        previous = point
      }
    }
    plot(down) { it.download }
    plot(up) { it.upload }
  }
  Detail(R.string.ml_recent)
}

@Composable
private fun RowScope.Speed(label: Int, arrow: String, bytes: Long, color: Color) {
  val rate = formatRate(bytes)
  Column(Modifier.weight(1f)) {
    Text(
        "$arrow ${stringResource(label)}",
        color = color,
        fontWeight = FontWeight.Medium,
        fontSize = 14.sp,
    )
    Text(
        rate.first,
        fontSize = 30.sp,
        lineHeight = 38.sp,
        letterSpacing = (-0.8).sp,
        fontWeight = FontWeight.Bold,
        maxLines = 1,
    )
    Text(rate.second, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
  }
}

@Composable
internal fun SharingControl(
    running: Boolean,
    requesting: Boolean,
    status: Int,
    ready: Boolean,
    start: () -> Unit,
) {
  val address by Sharing.address.collectAsState()
  val active = running && status == R.string.ml_active && address != null
  val joined =
      running &&
          address != null &&
          status in
              listOf(
                  R.string.ml_joined,
                  R.string.ml_active,
                  R.string.ml_exit_error,
                  R.string.ml_disabled,
              )
  val failed = !running && !requesting && status != 0
  val pending =
      requesting || running && status in listOf(R.string.ml_connecting, R.string.ml_reconnect, 0)
  val label =
      when {
        requesting -> R.string.ml_connecting
        joined -> R.string.ml_joined
        failed -> R.string.ml_retry
        !running -> R.string.ml_start
        status == 0 -> R.string.ml_stopping
        status == R.string.ml_wait || pending -> status
        else -> R.string.ml_failed
      }
  val tint by
      animateColorAsState(
          when {
            joined -> Color(0xFF007A59)
            running && !pending -> Color(0xFF735317)
            else -> Color(0xFF0066D6)
          },
          label = "connection",
      )
  Column {
    Button(
        onClick = start,
        enabled = ready && !running && !requesting,
        modifier =
            Modifier.fillMaxWidth().heightIn(min = 56.dp).semantics {
              liveRegion = LiveRegionMode.Polite
            },
        colors =
            ButtonDefaults.buttonColors(
                containerColor = tint,
                contentColor = Color.White,
                disabledContainerColor = tint,
                disabledContentColor = Color.White,
            ),
        shape = RoundedCornerShape(18.dp),
    ) {
      if (pending)
          CircularProgressIndicator(Modifier.size(20.dp), color = Color.White, strokeWidth = 2.dp)
      if (active) Pulse()
      if (active || pending) Spacer(Modifier.width(10.dp))
      Text(stringResource(label), fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
    }
    if (joined) {
      val sharing = if (status == R.string.ml_joined) R.string.ml_exit_pending else status
      Text(
          stringResource(R.string.ml_address, address.orEmpty()) + " · " + stringResource(sharing),
          Modifier.align(Alignment.CenterHorizontally).padding(top = 8.dp),
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          fontSize = 14.sp,
      )
    }
    if (running)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
          TextButton(
              onClick = Sharing::refresh,
              enabled = ready && joined && status != R.string.ml_disabled,
          ) {
            Text(stringResource(R.string.ml_refresh))
          }
          TextButton(onClick = Sharing::requestStop, enabled = status != 0) {
            Text(stringResource(R.string.ml_stop), color = MaterialTheme.colorScheme.error)
          }
        }
  }
}

@Composable
private fun Pulse() {
  val phase by
      rememberInfiniteTransition(label = "sharing")
          .animateFloat(
              0f,
              6.283185f,
              infiniteRepeatable(tween(1400, easing = LinearEasing)),
              label = "pulse",
          )
  Canvas(Modifier.size(24.dp)) {
    repeat(5) { i ->
      val x = size.width * (i + .5f) / 5
      val amp = size.height * (.24f + .14f * sin(phase - i * 1.2f))
      drawLine(
          Color.White,
          Offset(x, center.y - amp),
          Offset(x, center.y + amp),
          2.4.dp.toPx(),
          StrokeCap.Round,
      )
    }
  }
}
