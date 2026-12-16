package com.tailscale.ipn

import java.util.Locale

internal fun formatRate(bytes: Long): Pair<String, String> {
  val units = listOf("B/s", "KB/s", "MB/s", "GB/s", "TB/s")
  var unit = 0
  var value = bytes.coerceAtLeast(0).toDouble()
  while (value >= 999.95 && unit < units.lastIndex) {
    value /= 1000.0
    unit++
  }
  val pattern = if (unit == 0) "%.0f" else "%.1f"
  return String.format(Locale.US, pattern, value) to units[unit]
}

internal fun releaseCode(tag: String, draft: Boolean, prerelease: Boolean, installed: Int): Int? {
  if (draft || prerelease || !tag.matches(Regex("monite-[1-9][0-9]{0,9}"))) return null
  return tag.substringAfter('-').toIntOrNull()?.takeIf { it > installed }
}

internal data class LinkRate(val download: Long = 0, val upload: Long = 0)

internal data class LinkSample(val timeMs: Long, val download: Long, val upload: Long) {
  fun rateSince(previous: LinkSample): LinkRate {
    val elapsed = timeMs - previous.timeMs
    if (elapsed !in 1L..5000L) return LinkRate()
    fun rate(delta: Long) = (delta.coerceAtLeast(0) * 1000.0 / elapsed).toLong()
    return LinkRate(rate(download - previous.download), rate(upload - previous.upload))
  }
}
