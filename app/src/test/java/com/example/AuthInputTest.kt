package com.example

import com.example.data.tdlib.AuthInput
import com.example.data.tdlib.TdErrors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AuthInputTest {

    @Test
    fun phone_requiresCountryCodeAndReasonableLength() {
        assertNotNull(AuthInput.phoneError(""))
        assertNotNull(AuthInput.phoneError("5550192834"))
        assertNotNull(AuthInput.phoneError("+123"))
        assertNotNull(AuthInput.phoneError("+1234567890123456"))
        assertNull(AuthInput.phoneError("+1 (555) 019-2834"))
    }

    @Test
    fun normalizePhone_dropsFormattingCharacters() {
        assertEquals("+15550192834", AuthInput.normalizePhone(" +1 (555) 019-2834 "))
        assertEquals("15550192834", AuthInput.normalizePhone("1 555 019 2834"))
    }

    @Test
    fun code_mustBeDigitsOfPlausibleLength() {
        assertNotNull(AuthInput.codeError(""))
        assertNotNull(AuthInput.codeError("123"))
        assertNotNull(AuthInput.codeError("12a45"))
        assertNull(AuthInput.codeError("12345"))
        assertNull(AuthInput.codeError(" 123456 "))
    }

    @Test
    fun password_mustNotBeEmpty() {
        assertNotNull(AuthInput.passwordError(""))
        assertNull(AuthInput.passwordError("secret"))
    }

    @Test
    fun errors_areTranslatedToPlainLanguage() {
        assertTrue(TdErrors.friendly("PHONE_NUMBER_INVALID").contains("isn't valid"))
        assertTrue(TdErrors.friendly("PHONE_CODE_INVALID").contains("wrong"))
        assertTrue(TdErrors.friendly("PASSWORD_HASH_INVALID").contains("password"))
        assertTrue(TdErrors.friendly("FLOOD_WAIT_300").contains("5 minutes"))
        assertTrue(TdErrors.friendly("API_ID_INVALID").contains("TELEGRAM_API_ID"))
        assertEquals("Telegram error: SOMETHING_NEW", TdErrors.friendly("SOMETHING_NEW"))
    }

    @Test
    fun codeHint_saysWhereTheCodeWent() {
        assertTrue(TdErrors.codeHint("AuthenticationCodeTypeTelegramMessage").contains("Telegram app"))
        assertTrue(TdErrors.codeHint("AuthenticationCodeTypeSms").contains("SMS"))
        assertTrue(TdErrors.codeHint("AuthenticationCodeTypeCall").contains("call"))
        assertTrue(TdErrors.codeHint("AuthenticationCodeTypeFirebaseAndroid").contains("Resend"))
    }
}
