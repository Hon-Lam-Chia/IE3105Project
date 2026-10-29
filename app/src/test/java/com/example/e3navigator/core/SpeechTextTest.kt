package com.example.e3navigator.core

import org.junit.Assert.assertEquals
import org.junit.Test

class SpeechTextTest {
    @Test
    fun roomNumbersAreReadDigitByDigitNotAsDates() {
        assertEquals("You are at the door of tutorial room E 3, zero six, zero two.",
            SpeechText.forSpeech("You are at the door of tutorial room E3-06-02."))
        assertEquals("That is E 3, zero six, zero seven. E 3, zero six, zero two is the next door ahead.",
            SpeechText.forSpeech("That is E3-06-07. E3-06-02 is the next door ahead."))
        assertEquals("E 3, zero six male", SpeechText.forSpeech("E3-06 male"))
        assertEquals("Turn left in about 2 metres.", SpeechText.forSpeech("Turn left in about 2 metres."))
    }
}
