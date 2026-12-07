package ru.zetchat.app

import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

internal object PreviewCipher {
    fun open(key: ByteArray, iv: ByteArray, encrypted: ByteArray, chatId: String, messageId: String): ByteArray {
        require(key.size == 32 && iv.size == 12 && encrypted.size in 17..704)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        cipher.updateAAD("$chatId/$messageId/v1".toByteArray(Charsets.UTF_8))
        return cipher.doFinal(encrypted)
    }
}
