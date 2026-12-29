package com.xarvis.ai.agent

import com.xarvis.ai.device.AppNames
import com.xarvis.ai.device.InstalledApp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OpenCommandTest {
    @Test fun plainOpen() {
        for (t in listOf("open Calculator", "Open the calculator app.", "xarvis, open calculator please", "launch Calculator", "can you open my calculator?", "Calculator kholo", "open up calculator now"))
            assertEquals(t, "calculator", OpenCommand.parse(t)?.lowercase())
        assertEquals("Samsung Notes", OpenCommand.parse("open Samsung Notes"))
    }

    @Test fun everythingLongerIsForOthers() {
        for (t in listOf(
            "open WhatsApp and call Ali", "open calculator on my S22", "open Chrome, search for Mars", "open https://a.com",
            "how do I open calculator", "I want an open calculator", "open", "opening hours", "start the car", "open settings then wifi",
        )) assertNull(t, OpenCommand.parse(t))
    }

    @Test fun onlyARealApp() {
        val phone = listOf(
            InstalledApp("Calculator", "com.sec.android.app.popupcalculator"), InstalledApp("My Files", "com.sec.android.app.myfiles"),
            InstalledApp("Door Lock Pro", "com.door"), InstalledApp("Maps", "com.google.android.apps.maps"),
        )
        assertEquals("Calculator", AppNames.sure("calculator", phone)?.label)
        assertEquals("My Files", AppNames.sure("files", phone)?.label)
        assertEquals("Maps", AppNames.sure("maps", phone)?.label)
        for (n in listOf("door", "calc", "the window", "mind maps", "youtube")) assertNull(n, AppNames.sure(n, phone))
    }
}
