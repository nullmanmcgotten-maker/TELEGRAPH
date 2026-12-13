package com.example.data.tdlib

/** Input checks for the phone sign-in form. Each *Error returns a user-facing message, or null if fine. */
object AuthInput {

    /** Keeps digits and a leading '+', dropping spaces, dashes and brackets. */
    fun normalizePhone(input: String): String {
        val trimmed = input.trim()
        val digits = trimmed.filter { it.isDigit() }
        return if (trimmed.startsWith("+")) "+$digits" else digits
    }

    fun phoneError(input: String): String? {
        val phone = normalizePhone(input)
        if (phone.isEmpty()) return "Enter your phone number with country code, e.g. +1 234 567 8900"
        if (!phone.startsWith("+")) return "Start with the country code, e.g. +1 234 567 8900"
        if (phone.length - 1 !in 7..15) return "A phone number has 7 to 15 digits including the country code"
        return null
    }

    fun codeError(input: String): String? {
        val code = input.trim()
        if (code.length !in 4..8 || !code.all { it.isDigit() }) return "Enter the login code Telegram sent you"
        return null
    }

    fun passwordError(input: String): String? =
        if (input.isEmpty()) "Enter your two-step verification password" else null
}

/** Turns raw TDLib error text and code types into messages a person can act on. */
object TdErrors {

    fun friendly(raw: String?): String {
        val message = raw.orEmpty().trim()
        val upper = message.uppercase()
        return when {
            "PHONE_NUMBER_INVALID" in upper ->
                "Telegram says that phone number isn't valid. Check the country code and digits."
            "PHONE_NUMBER_BANNED" in upper ->
                "Telegram has banned this phone number from signing in."
            "FLOOD" in upper || "TOO MANY REQUESTS" in upper -> {
                val seconds = Regex("\\d+").find(message)?.value?.toIntOrNull()
                if (seconds != null) "Too many attempts. Wait ${formatWait(seconds)} and try again."
                else "Too many attempts. Wait a while and try again."
            }
            "PHONE_CODE_INVALID" in upper || "PHONE_CODE_EMPTY" in upper ->
                "That code is wrong. Check it and try again."
            "PHONE_CODE_EXPIRED" in upper ->
                "That code has expired. Tap \"Resend code\" for a new one."
            "PASSWORD_HASH_INVALID" in upper ->
                "Wrong two-step verification password."
            "API_ID_INVALID" in upper || "API_ID_PUBLISHED_FLOOD" in upper ->
                "Telegram rejected this build's API credentials. Check the TELEGRAM_API_ID and TELEGRAM_API_HASH secrets."
            "RESEND" in upper ->
                "Telegram won't send another code yet. Wait for the timer and try again."
            message.isEmpty() -> "Telegram returned an error. Try again."
            else -> "Telegram error: $message"
        }
    }

    /** Says where the login code went, from the TDLib code-type class name (e.g. "AuthenticationCodeTypeSms"). */
    fun codeHint(typeName: String): String = when {
        "TelegramMessage" in typeName ->
            "Telegram sent the code to your Telegram app on another device. Look for a message from \"Telegram\"."
        "MissedCall" in typeName || "FlashCall" in typeName ->
            "Telegram will call your phone. The code is the last digits of the calling number."
        "Call" in typeName -> "Telegram will call you and read the code out."
        "Sms" in typeName -> "Telegram sent the code by SMS to your phone."
        "Firebase" in typeName ->
            "Telegram wants to verify this device first, which this app can't do yet. Tap \"Resend code\" to get the code another way."
        "Fragment" in typeName -> "Telegram sent the code through Fragment. Open the link in your Telegram app."
        else -> "Telegram sent you a login code."
    }

    private fun formatWait(seconds: Int): String = when {
        seconds < 60 -> "$seconds seconds"
        seconds < 3600 -> "${(seconds + 59) / 60} minutes"
        else -> "${(seconds + 3599) / 3600} hours"
    }
}
