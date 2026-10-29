package com.example.e3navigator.core

/**
 * Rewrites text for the speech engine. Android's text-to-speech reads "E3-06-02" as a date
 * ("E 3 June 0 2"), so room numbers are spelt out digit by digit: "E 3, zero six, zero two".
 * Only what is spoken changes; the screen and the logs keep "E3-06-02".
 */
object SpeechText {
    private val room = Regex("""\b([A-Z])(\d)-(\d{2})(?:-(\d{2}))?\b""")
    private val digitWords = listOf("zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine")

    fun forSpeech(text: String): String = room.replace(text) { m ->
        val (letter, block, level, roomNo) = m.destructured
        listOfNotNull("$letter $block", digits(level), roomNo.takeIf { it.isNotEmpty() }?.let { digits(it) })
            .joinToString(", ")
    }

    private fun digits(d: String) = d.map { digitWords[it - '0'] }.joinToString(" ")
}
