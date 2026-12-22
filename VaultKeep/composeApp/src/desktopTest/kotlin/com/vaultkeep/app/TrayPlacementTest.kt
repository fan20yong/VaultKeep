package com.vaultkeep.app

import java.awt.Dimension
import java.awt.Insets
import java.awt.Point
import java.awt.Rectangle
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TrayPlacementTest {
    @Test fun staysNearPointerAndInsideWorkArea() {
        val menu = Dimension(170, 158)
        val insets = Insets(0, 0, 40, 0)
        val bounds = Rectangle(0, 0, 1536, 864)
        assertEquals(Point(1005, 537), trayMenuLocation(Point(1000, 700), menu, bounds, insets))
        assertEquals(Point(1325, 20), trayMenuLocation(Point(1500, 15), menu, bounds, insets))
        val other = Rectangle(-1280, -120, 1280, 900)
        val origin = trayMenuLocation(Point(-20, 775), menu, other, insets)
        assertTrue(other.contains(Rectangle(origin, menu)))
        assertTrue(origin.y + menu.height <= 740)
        assertEquals(-195, origin.x)
    }
}
