package com.owen282000.lifedashboard

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppInFrontTest {

    private val main = "main"
    private val other = "other"

    @After
    fun leaveAll() {
        AppInFront.left(main)
        AppInFront.left(other)
    }

    @Test
    fun `each stay in front has a number of its own`() {
        assertNull(AppInFront.visit)
        AppInFront.entered(main)
        val first = AppInFront.visit
        assertNotNull(first)
        AppInFront.left(main)
        assertNull(AppInFront.visit)
        AppInFront.entered(main)
        assertNotEquals("away and back is another visit", first, AppInFront.visit)
    }

    @Test
    fun `the app stays in front while one of its screens is`() {
        AppInFront.entered(main)
        val visit = AppInFront.visit
        AppInFront.entered(other)
        AppInFront.left(main)
        assertEquals(visit, AppInFront.visit)
        AppInFront.left(other)
        assertNull(AppInFront.visit)
        AppInFront.left(other)
        assertNull("left twice", AppInFront.visit)
    }

    @Test
    fun `without the background permission reads only count in front, also on a Health Connect that does not know it`() {
        val read = "android.permission.health.READ_STEPS"
        assertTrue(BackgroundAccess.onlyInFront(setOf(read)))
        assertFalse(BackgroundAccess.onlyInFront(setOf(read, HealthConnectManager.BACKGROUND_PERMISSION)))
        assertFalse("nothing to grant there", BackgroundAccess.missing(setOf(read), readsTypes = true, featureAvailable = false))
    }
}
