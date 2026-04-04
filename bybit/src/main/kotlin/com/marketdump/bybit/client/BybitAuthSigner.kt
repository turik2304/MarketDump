package com.marketdump.bybit.client

import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

internal object BybitAuthSigner {

    fun signRest(
        timestamp: Long,
        apiKey: String,
        secretKey: String,
        recvWindow: Long = 5000,
        payload: String,
    ): String {
        val message = "$timestamp$apiKey$recvWindow$payload"
        return hmacSha256(message, secretKey)
    }

    fun signWs(apiKey: String, secretKey: String, expires: Long): String {
        val message = "GET/realtime$expires"
        return hmacSha256(message, secretKey)
    }

    private fun hmacSha256(message: String, secret: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(), "HmacSHA256"))
        return mac.doFinal(message.toByteArray()).joinToString("") { "%02x".format(it) }
    }
}
