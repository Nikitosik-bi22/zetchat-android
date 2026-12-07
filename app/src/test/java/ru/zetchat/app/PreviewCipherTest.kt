package ru.zetchat.app

import java.util.Base64
import javax.crypto.AEADBadTagException
import org.junit.Assert.assertEquals
import org.junit.Test

class PreviewCipherTest {
    private val key = ByteArray(32) { it.toByte() }
    private val iv = ByteArray(12) { (120 + it).toByte() }
    private val ciphertext = Base64.getUrlDecoder().decode("wck-XkyeJSL5RZgyleG_zn1ua9L4XKwUJUFL1-VH_TtH")

    @Test fun opensSenderVector() {
        assertEquals("Привет 😺", PreviewCipher.open(key, iv, ciphertext, "chat-id", "message-id").toString(Charsets.UTF_8))
    }

    @Test(expected = AEADBadTagException::class) fun rejectsAnotherMessage() {
        PreviewCipher.open(key, iv, ciphertext, "chat-id", "other-message")
    }

    @Test(expected = AEADBadTagException::class) fun rejectsTampering() {
        val tampered = ciphertext.copyOf()
        tampered[0] = (tampered[0].toInt() xor 1).toByte()
        PreviewCipher.open(key, iv, tampered, "chat-id", "message-id")
    }
}
