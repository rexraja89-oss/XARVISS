package com.xarvis.ai.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CallOnOtherPhoneTest {
    private val tab = setOf("tab")
    private val s22 = setOf("rex", "s22", "ultra", "galaxy")

    @Test fun answerThere() {
        assertEquals(true, CallOnOtherPhone.parse("xarvis receive this call on g-tab", tab))
        assertEquals(true, CallOnOtherPhone.parse("answer the call on my G-tab", tab))
        assertEquals(true, CallOnOtherPhone.parse("pick up the call on my S22", s22))
    }

    @Test fun endThere() {
        assertEquals(false, CallOnOtherPhone.parse("end the call on my S22", s22))
        assertEquals(false, CallOnOtherPhone.parse("reject this call on the G-tab.", tab))
    }

    @Test fun leftAlone() {
        assertNull(CallOnOtherPhone.parse("receive this call", tab)) // this phone: PhoneControl does it
        assertNull(CallOnOtherPhone.parse("open WhatsApp on my G-tab", tab))
        assertNull(CallOnOtherPhone.parse("answer the call on my G-tab", emptySet()))
    }
}
