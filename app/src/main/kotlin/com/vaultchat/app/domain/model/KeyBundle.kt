package com.vaultchat.app.domain.model

data class EncryptionSessionInfo(
    val chatId: String,
    val peerName: String,
    val safetyNumber: String,
    val localFingerprintHex: String,
    val peerEcFingerprintHex: String,
    val peerRsaFingerprintHex: String,
    val cipherSuite: String = "AES-256-GCM (96-bit IV, 128-bit tag)",
    val keyExchangeSuite: String = "ECDH P-256 (X3DH) + RSA-3072-OAEP + HKDF-SHA256",
    val dhRatchetStep: Int = 0,
    val messagesSentInChain: Int = 0,
    val messagesReceivedInChain: Int = 0,
    val isVerified: Boolean = false
)
