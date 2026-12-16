package com.tailscale.ipn

// The control server assigns individual IPv4 addresses from 100.110.0.0/16.
internal fun moniteAddress(vpn: Boolean, running: Boolean, addresses: List<String>?): String? {
  if (!vpn || !running) return null
  for (prefix in addresses.orEmpty()) {
    val ip = prefix.removeSuffix("/32")
    val octets = ip.split('.')
    if (octets.size != 4 || octets[0] != "100" || octets[1] != "110") continue
    if (octets.drop(2).all { part ->
          val n = part.toIntOrNull()
          n != null && n in 0..255 && part == n.toString()
        }) return ip
  }
  return null
}
