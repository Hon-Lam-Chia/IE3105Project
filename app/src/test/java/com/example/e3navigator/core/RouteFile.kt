package com.example.e3navigator.core

import java.io.File

/**
 * Loads the real assets/routes/e3_route.json for JVM tests (org.json is Android-only, so this
 * has a minimal JSON reader). Field mapping mirrors data/RouteLoader.kt.
 */
object RouteFile {
    fun load(): Route {
        val candidates = listOf(
            "src/main/assets/routes/e3_route.json",
            "app/src/main/assets/routes/e3_route.json",
            System.getProperty("e3.route") ?: "",
        )
        val f = candidates.map { File(it) }.firstOrNull { it.isFile } ?: error("e3_route.json not found from ${File(".").absolutePath}")
        @Suppress("UNCHECKED_CAST")
        val o = Json(f.readText()).value() as Map<String, Any?>
        val segs = (o["segments"] as List<*>).map { it as Map<String, Any?> }.map { s ->
            Segment(
                id = s["id"] as String, from = s["from"] as String, to = s["to"] as String,
                lengthM = (s["lengthM"] as Number).toDouble(),
                endAction = EndAction.valueOf(s["endAction"] as String),
                startInstruction = s["startInstruction"] as String?,
                startTurn = (s["startTurn"] as String?)?.let { TurnDir.valueOf(it) },
                arrivalMessage = s["arrivalMessage"] as String?,
                arrivalSide = (s["arrivalSide"] as String?)?.let { TurnDir.valueOf(it) },
                maxSigmaM = (s["maxSigmaM"] as Number?)?.toDouble(),
                endsAtWall = s["endsAtWall"] as Boolean? ?: false,
                beforeTargetPlates = (s["beforeTargetPlates"] as List<*>?)?.map { it as String } ?: emptyList(),
                pastTargetPlates = (s["pastTargetPlates"] as List<*>?)?.map { it as String } ?: emptyList(),
                landmarks = (s["landmarks"] as List<*>? ?: emptyList<Any>()).map { it as Map<String, Any?> }.map { l ->
                    Landmark(
                        id = l["id"] as String, text = l["text"] as String,
                        positionM = (l["positionM"] as Number).toDouble(),
                        announce = l["announce"] as String?,
                        confirmsArrival = l["confirmsArrival"] as Boolean? ?: false,
                        aliases = (l["aliases"] as List<*>?)?.map { it as String } ?: emptyList(),
                        sightingDistanceM = (l["sightingDistanceM"] as Number?)?.toDouble(),
                        rangeFromSize = l["rangeFromSize"] as Boolean? ?: false,
                        sigmaM = (l["sigmaM"] as Number?)?.toDouble(),
                        repeatedElsewhere = l["repeatedElsewhere"] as Boolean? ?: false,
                        readRangeM = (l["readRangeM"] as List<*>?)?.map { (it as Number).toDouble() },
                        side = (l["side"] as String?)?.let { TurnDir.valueOf(it) },
                    )
                },
            )
        }
        return Route(o["routeId"] as String, (o["name"] as String?) ?: "", segs)
    }

    private class Json(val t: String) {
        var i = 0
        fun ws() { while (i < t.length && t[i].isWhitespace()) i++ }
        fun value(): Any? {
            ws()
            return when (t[i]) {
                '{' -> { i++; val m = LinkedHashMap<String, Any?>(); ws()
                    if (t[i] == '}') { i++; return m }
                    while (true) { ws(); val k = str(); ws(); i++ /* : */; m[k] = value(); ws()
                        if (t[i++] == '}') return m } ; @Suppress("UNREACHABLE_CODE") m }
                '[' -> { i++; val a = ArrayList<Any?>(); ws()
                    if (t[i] == ']') { i++; return a }
                    while (true) { a += value(); ws(); if (t[i++] == ']') return a } ; @Suppress("UNREACHABLE_CODE") a }
                '"' -> str()
                't' -> { i += 4; true }
                'f' -> { i += 5; false }
                'n' -> { i += 4; null }
                else -> { val st = i; while (i < t.length && (t[i].isDigit() || t[i] in "+-.eE")) i++; t.substring(st, i).toDouble() }
            }
        }
        fun str(): String {
            i++; val sb = StringBuilder()
            while (t[i] != '"') {
                if (t[i] == '\\') { i++; sb.append(when (t[i]) { 'n' -> '\n'; 't' -> '\t'; 'u' -> { val c = t.substring(i + 1, i + 5).toInt(16).toChar(); i += 4; c }; else -> t[i] }) }
                else sb.append(t[i])
                i++
            }
            i++; return sb.toString()
        }
    }
}
