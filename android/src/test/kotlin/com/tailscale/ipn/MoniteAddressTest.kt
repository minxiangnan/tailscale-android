package com.tailscale.ipn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MoniteAddressTest {
  private val addresses = listOf("fd7a:115c:a1e0:110::1/128", "100.110.0.12/32")

  @Test fun requiresLiveVpnAndEngine() {
    assertNull(moniteAddress(false, true, addresses))
    assertNull(moniteAddress(true, false, addresses))
    assertNull(moniteAddress(true, true, null))
    assertEquals("100.110.0.12", moniteAddress(true, true, addresses))
  }

  @Test fun rejectsOtherNetworksAndRoutes() {
    for (address in listOf("100.111.0.1/32", "100.110.0.0/16", "100.110.1.256", "100.110.1.1/32/32", "192.168.0.1")) {
      assertNull(moniteAddress(true, true, listOf(address)))
    }
  }
}
