package com.theadidev.xync

import com.theadidev.xync.connection.ConnStatus
import com.theadidev.xync.connection.TileLook
import com.theadidev.xync.connection.TileLook.Tap
import org.junit.Assert.assertEquals
import org.junit.Test

class TileTest {
    @Test fun connectedShowsTheMacAndDisconnects() =
        assertEquals(TileLook(true, "My Mac", "Connected", Tap.Disconnect), TileLook.of(ConnStatus.Connected("My Mac", "1.2.3.4:1"), "My Mac"))

    @Test fun offOrAwayOffersReconnect() {
        val reconnect = TileLook(false, "Reconnect", "My Mac", Tap.Reconnect)
        assertEquals(reconnect, TileLook.of(ConnStatus.Stopped, "My Mac"))
        assertEquals(reconnect, TileLook.of(ConnStatus.Searching("My Mac"), "My Mac"))
        assertEquals(reconnect, TileLook.of(ConnStatus.PausedByMac("My Mac"), "My Mac"))
        assertEquals(Tap.Reconnect, TileLook.of(ConnStatus.Connecting("My Mac", "x"), "My Mac").tap)
    }

    @Test fun whatNeedsTheAppOpensIt() {
        for (s in listOf(ConnStatus.Stopped, ConnStatus.NotPaired)) assertEquals(Tap.OpenApp, TileLook.of(s, null).tap)
        for (s in listOf(ConnStatus.NotPaired, ConnStatus.Rejected("no"), ConnStatus.VersionMismatch(9), ConnStatus.Pairing("My Mac", "123")))
            assertEquals(Tap.OpenApp, TileLook.of(s, "My Mac").tap)
    }
}
