package com.example.data.tdlib

/** Turns whatever the user typed (@name, t.me/name, https://t.me/name/123) into a public username. */
sealed class TgTarget {
    data class Username(val name: String) : TgTarget()
    /** t.me/+hash, t.me/joinchat/..., t.me/c/...: needs membership, can't be looked up publicly. */
    object PrivateLink : TgTarget()
    object Invalid : TgTarget()
}

object TgLinks {
    private val usernameRegex = Regex("^[A-Za-z][A-Za-z0-9_]{3,31}$")

    fun parse(input: String): TgTarget {
        var s = input.trim()
        if (s.isEmpty()) return TgTarget.Invalid
        s = s.removePrefix("https://").removePrefix("http://")
        val hosts = listOf("t.me/", "telegram.me/", "telegram.dog/", "www.t.me/")
        val host = hosts.firstOrNull { s.startsWith(it, ignoreCase = true) }
        if (host != null) s = s.substring(host.length)
        s = s.removePrefix("s/") // t.me/s/name web preview links
        s = s.removePrefix("@")
        val first = s.split('/', '?', '#').firstOrNull().orEmpty()
        if (first.startsWith("+") || first.equals("joinchat", true) || first == "c") return TgTarget.PrivateLink
        return if (usernameRegex.matches(first)) TgTarget.Username(first) else TgTarget.Invalid
    }
}
