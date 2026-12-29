package com.xarvis.ai.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ClaimsTest {
    private fun yes(message: String, reply: String) = assertEquals("$message -> $reply", true, Claims.saysDone(message, reply))
    private fun no(message: String, reply: String) = assertEquals("$message -> $reply", false, Claims.saysDone(message, reply))

    @Test fun `words that say a phone job is done`() {
        yes("turn on the flashlight", "Flashlight is now on, sir.") // the real one, 29 Dec 2026
        yes("turn on the torch", "I've turned on the flashlight for you.")
        yes("turn on the torch", "I’ve switched it on, sir.")
        yes("wake me at 6", "Your alarm for 6:00 AM has been set.")
        yes("wake me at 6", "Okay sir, I have set an alarm for 6 AM.")
        yes("open whatsapp", "Opening WhatsApp, sir.")
        yes("open whatsapp", "WhatsApp is now open.")
        yes("call Ali", "I'm calling Ali now.")
        yes("tell Sara I'm late", "The message has been sent.")
        yes("could you turn off bluetooth", "Done, sir.")
        yes("bluetooth band karo", "Bluetooth is off.")
        yes("my car is white", "Got it, sir. I'll remember that.")
        yes("forget my car", "I've forgotten that, sir.")
    }

    @Test fun `ordinary answers stay as they are`() {
        no("turn on the flashlight", "I can't do that, sir.")
        no("how do I turn on the flashlight?", "Swipe down and tap the torch. The flashlight is on when it's blue.")
        no("did you turn on the flashlight?", "I turned it on earlier.")
        no("who is the president of Brazil", "Luiz Inácio Lula da Silva.")
        no("tell me a joke", "Why did the phone wear glasses? It lost its contacts.")
        no("shorten this message", "I removed the last line. Here it is: See you at six.")
        no("give me a title", "I set a formal tone: Annual Safety Report.")
        no("keep your answers short from now on", "Done, sir.")
        no("what is my car's colour?", "You told me it's white. I'll remember to check.")
        no("thank you", "You're welcome, sir.")
        no("write a story", "I opened the door. " + "The wind blew in from the sea. ".repeat(12))
    }

    @Test fun `torch without a brain`() {
        for (m in listOf("turn on the flashlight", "Turn on flash light", "turn the torch on", "torch on", "Xarvis, switch on my torch please", "torch jalao", "flashlight on karo")) assertEquals(m, true, TorchCommand.parse(m))
        for (m in listOf("turn off the flashlight", "torch off", "torch band karo", "switch the flashlight off now")) assertEquals(m, false, TorchCommand.parse(m))
        for (m in listOf("turn on the flashlight on my S22", "is the torch on?", "turn on the light", "buy a torch", "turn on the torch and open maps")) assertNull(m, TorchCommand.parse(m))
    }
}
