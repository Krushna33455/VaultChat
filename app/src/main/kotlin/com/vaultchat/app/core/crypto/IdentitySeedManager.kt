package com.vaultchat.app.core.crypto

import android.graphics.Bitmap
import android.graphics.Color
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.math.BigInteger
import java.nio.ByteBuffer
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPrivateKeySpec
import java.security.spec.ECPublicKeySpec
import java.util.Base64
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

@Serializable
data class OwnerProfileRecord(
    val fullName: String,
    val username: String,
    val userId: String,
    val hashId: String,
    val ecPubBase64: String,
    val ecPrivBase64: String,
    val inboxTopic: String,
    val seedHex: String,
    val recoveryPhrase: String,
    val createdAtMs: Long = System.currentTimeMillis()
) {
    val initials: String
        get() = fullName.ifBlank { username }
            .trim()
            .split(Regex("\\s+"))
            .filter { it.isNotEmpty() }
            .take(2)
            .joinToString("") { it.first().uppercase() }
            .ifEmpty { "VC" }
}

@Serializable
data class ContactCardPayload(
    val v: Int = 1,
    val id: String,
    val h: String,
    val p: String,
    val n: String,
    val u: String = ""
)

@Serializable
data class BackupContactEntry(
    val userId: String,
    val hashId: String,
    val displayName: String,
    val customName: String = "",
    val username: String = "",
    val ecPubBase64: String,
    val inboxTopic: String = ""
)

@Serializable
data class VaultBackupPayload(
    val v: Int = 1,
    val seedHex: String,
    val fullName: String,
    val username: String,
    val contacts: List<BackupContactEntry> = emptyList(),
    val exportedAtMs: Long = System.currentTimeMillis()
)

/**
 * Manages the permanent phone-numberless, email-less cryptographic user identity:
 * - Generates a random 12-byte entropy seed represented as a 12-word recovery phrase.
 * - Stretches the phrase with PBKDF2-HMAC-SHA256 (100,000 rounds) and deterministically
 *   derives a NIST P-256 (secp256r1) ECDH keypair, globally unique `userId`, short `hashId`,
 *   and public encrypted `inboxTopic`.
 * - Restoring the 12-word phrase after uninstall/reinstall (or on a new phone) regenerates
 *   the exact same private key, public key, userId, hashId, and inboxTopic with zero server.
 * - Supports passphrase-encrypted `.vcbackup` export/import including contacts & custom names.
 */
class IdentitySeedManager(
    private val storageFile: File,
    private val masterKeyProvider: MasterKeyProvider,
    private val aesGcmCipher: AesGcmCipher = AesGcmCipher(),
    private val json: Json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
) {
    companion object {
        const val CONTACT_PREFIX = "vaultchat://contact#"
        private val CONTACT_REGEX = Regex("vaultchat://contact#[A-Za-z0-9_\\-=]+")
        private const val PBKDF2_ROUNDS = 100_000
        private const val BACKUP_MAGIC = "VCB1"

        // 256 distinct, easy-to-type English words (index 0..255 = 1 byte per word; 12 words = 96 bits stretched with PBKDF2-100k)
        val WORDLIST: List<String> = listOf(
            "able", "acid", "aged", "also", "arch", "area", "army", "atom",
            "aunt", "auto", "baby", "back", "bake", "ball", "band", "bank",
            "barn", "base", "bath", "bear", "beat", "bell", "belt", "best",
            "bike", "bird", "blue", "boat", "body", "bold", "bone", "book",
            "born", "boss", "bowl", "bulk", "busy", "cafe", "cake", "calm",
            "camp", "card", "care", "cart", "case", "cash", "cast", "cave",
            "cell", "chat", "chef", "chip", "city", "clay", "clip", "club",
            "coal", "coat", "code", "coin", "cold", "comb", "come", "cook",
            "cool", "copy", "core", "corn", "cost", "cozy", "crew", "crop",
            "cube", "cure", "cute", "dark", "dash", "data", "date", "dawn",
            "deal", "deck", "deep", "deer", "desk", "dial", "dice", "diet",
            "dirt", "dish", "dock", "dome", "door", "dose", "draw", "drop",
            "drum", "duck", "dune", "dusk", "dust", "duty", "each", "earn",
            "east", "easy", "echo", "edge", "edit", "else", "epic", "even",
            "ever", "exit", "face", "fact", "fade", "fair", "fall", "fame",
            "farm", "fast", "fear", "feed", "feel", "file", "fill", "film",
            "find", "fine", "fire", "firm", "fish", "flag", "flat", "flow",
            "foam", "fold", "folk", "food", "foot", "ford", "fork", "form",
            "fort", "free", "frog", "fuel", "full", "fund", "gain", "game",
            "gate", "gear", "gift", "girl", "give", "glad", "glow", "glue",
            "goal", "goat", "gold", "golf", "good", "gray", "grid", "grin",
            "grip", "grow", "gulf", "hair", "half", "hall", "hand", "hang",
            "hard", "harp", "hawk", "head", "heal", "heap", "heat", "help",
            "herb", "herd", "hero", "hide", "high", "hike", "hill", "hint",
            "hire", "hold", "hole", "home", "hood", "hook", "hope", "horn",
            "host", "hour", "huge", "hunt", "hurt", "icon", "idea", "inch",
            "info", "into", "iron", "item", "jade", "jazz", "jeep", "join",
            "joke", "jump", "june", "just", "keep", "kelp", "kept", "kick",
            "kind", "king", "kite", "knee", "knot", "know", "lake", "lamp",
            "land", "lane", "last", "late", "lava", "lawn", "lead", "leaf",
            "lean", "left", "lend", "lens", "life", "lift", "like", "lime",
            "line", "link", "lion", "list", "live", "load", "loan", "lock"
        )

        private val WORD_TO_INDEX: Map<String, Int> = WORDLIST.withIndex().associate { (i, w) -> w to i }

        fun deriveInboxTopic(userId: String, ecPubBase64: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest("VaultChat_Inbox_v1|$userId|$ecPubBase64".toByteArray(Charsets.UTF_8))
            return "vc_in_" + digest.take(10).joinToString("") { "%02x".format(it) }
        }

        fun deriveHashId(userId: String): String {
            val clean = userId.uppercase().take(10)
            return if (clean.length >= 10) {
                "${clean.substring(0, 4)}-${clean.substring(4, 8)}-${clean.substring(8, 10)}"
            } else clean
        }

        fun extractContactLink(raw: String): String? {
            val trimmed = raw.trim()
            return CONTACT_REGEX.find(trimmed)?.value
                ?: if (trimmed.startsWith(CONTACT_PREFIX)) trimmed else null
        }

        fun generateQrBitmap(content: String, sizePx: Int = 512): Bitmap? {
            return runCatching {
                val hints = mapOf(
                    EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.L,
                    EncodeHintType.MARGIN to 1
                )
                val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx, hints)
                val pixels = IntArray(sizePx * sizePx)
                for (y in 0 until sizePx) {
                    val rowOffset = y * sizePx
                    for (x in 0 until sizePx) {
                        pixels[rowOffset + x] = if (matrix.get(x, y)) Color.BLACK else Color.WHITE
                    }
                }
                Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888).apply {
                    setPixels(pixels, 0, sizePx, 0, 0, sizePx, sizePx)
                }
            }.getOrNull()
        }

        private val P256_P = BigInteger(1, "FFFFFFFF00000001000000000000000000000000FFFFFFFFFFFFFFFFFFFFFFFF".chunked(2).map { it.toInt(16).toByte() }.toByteArray())
        private val P256_A = P256_P.subtract(BigInteger.valueOf(3))
        private val P256_B = BigInteger(1, "5AC635D8AA3A93E7B3EBBD55769886BC651D06B0CC53B0F63BCE3C3E27D2604B".chunked(2).map { it.toInt(16).toByte() }.toByteArray())
        private val P256_SQRT_EXP = P256_P.add(BigInteger.ONE).shiftRight(2)

        private fun fixed32(value: BigInteger): ByteArray {
            val raw = value.toByteArray()
            val out = ByteArray(32)
            val srcPos = if (raw.size > 32) raw.size - 32 else 0
            val copyLen = raw.size - srcPos
            System.arraycopy(raw, srcPos, out, 32 - copyLen, copyLen)
            return out
        }
    }

    private val lock = Any()
    private val secureRandom = SecureRandom()
    private val b64UrlEnc = Base64.getUrlEncoder().withoutPadding()
    private val b64UrlDec = Base64.getUrlDecoder()
    @Volatile
    private var cached: OwnerProfileRecord? = null

    fun getOrCreateProfile(): OwnerProfileRecord = synchronized(lock) {
        cached?.let { return@synchronized it }
        loadFromDisk()?.let {
            cached = it
            return@synchronized it
        }
        val seedBytes = ByteArray(12).also { secureRandom.nextBytes(it) }
        val profile = buildProfileFromSeed(seedBytes, fullName = "Vault User", username = "")
        cached = profile
        persistToDisk(profile)
        profile
    }

    fun updateProfileNames(fullName: String, username: String): OwnerProfileRecord = synchronized(lock) {
        val current = getOrCreateProfile()
        val cleanName = fullName.trim().ifEmpty { current.fullName }
        val cleanUser = username.trim().removePrefix("@").lowercase()
            .replace(Regex("[^a-z0-9._-]"), "")
            .take(24)
        val updated = current.copy(fullName = cleanName, username = cleanUser)
        cached = updated
        persistToDisk(updated)
        updated
    }

    fun restoreFromPhrase(phrase: String, fullName: String? = null, username: String? = null): OwnerProfileRecord =
        synchronized(lock) {
            val seedBytes = decodePhraseToSeed(phrase)
            val current = cached
            val profile = buildProfileFromSeed(
                seedBytes = seedBytes,
                fullName = fullName?.trim()?.ifEmpty { null } ?: current?.fullName ?: "Vault User",
                username = username?.trim()?.removePrefix("@")?.lowercase() ?: current?.username.orEmpty()
            )
            cached = profile
            persistToDisk(profile)
            profile
        }

    /**
     * Compact binary v2 QR link (~70 chars total instead of ~340 JSON chars) using a
     * 33-byte compressed NIST P-256 public key so the QR has far fewer, larger, clearer dots.
     */
    fun buildContactLink(profile: OwnerProfileRecord = getOrCreateProfile()): String {
        val spkiBytes = b64UrlDec.decode(profile.ecPubBase64)
        val kf = KeyFactory.getInstance("EC")
        val pubKey = kf.generatePublic(java.security.spec.X509EncodedKeySpec(spkiBytes)) as ECPublicKey
        val point = pubKey.w
        val prefix = if (point.affineY.testBit(0)) 0x03.toByte() else 0x02.toByte()
        val xBytes = fixed32(point.affineX)
        val nameBytes = profile.fullName.trim().take(32).toByteArray(Charsets.UTF_8)
        val userBytes = profile.username.trim().take(24).toByteArray(Charsets.UTF_8)
        val buf = ByteBuffer.allocate(1 + 1 + 32 + 1 + nameBytes.size + 1 + userBytes.size)
        buf.put(0x02.toByte()) // Compact v2 format
        buf.put(prefix).put(xBytes)
        buf.put(nameBytes.size.toByte()).put(nameBytes)
        buf.put(userBytes.size.toByte()).put(userBytes)
        return "$CONTACT_PREFIX${b64UrlEnc.encodeToString(buf.array())}"
    }

    fun parseContactLink(raw: String): ContactCardPayload {
        val link = extractContactLink(raw)
            ?: throw IllegalArgumentException("Invalid contact link or QR code.")
        val fragment = link.removePrefix(CONTACT_PREFIX)
        val bytes = b64UrlDec.decode(fragment)
        if (bytes.size >= 36 && bytes[0] == 0x02.toByte()) {
            val buf = ByteBuffer.wrap(bytes)
            buf.get() // version 0x02
            val prefix = buf.get().toInt() and 0xFF
            require(prefix == 0x02 || prefix == 0x03) { "Invalid compressed key prefix" }
            val xBytes = ByteArray(32).also { buf.get(it) }
            val nameLen = buf.get().toInt() and 0xFF
            val name = ByteArray(nameLen).also { buf.get(it) }.toString(Charsets.UTF_8)
            val userLen = if (buf.hasRemaining()) buf.get().toInt() and 0xFF else 0
            val username = if (userLen > 0 && buf.remaining() >= userLen) {
                ByteArray(userLen).also { buf.get(it) }.toString(Charsets.UTF_8)
            } else ""

            val x = BigInteger(1, xBytes)
            val rhs = x.pow(3).add(P256_A.multiply(x)).add(P256_B).mod(P256_P)
            var y = rhs.modPow(P256_SQRT_EXP, P256_P)
            require(y.pow(2).mod(P256_P) == rhs) { "Invalid curve point in QR code" }
            if (y.testBit(0) != (prefix == 0x03)) {
                y = P256_P.subtract(y)
            }
            val params = AlgorithmParameters.getInstance("EC").apply {
                init(ECGenParameterSpec("secp256r1"))
            }
            val ecSpec = params.getParameterSpec(ECParameterSpec::class.java)
            val pubKey = KeyFactory.getInstance("EC")
                .generatePublic(ECPublicKeySpec(ECPoint(x, y), ecSpec)) as ECPublicKey
            val spkiBytes = pubKey.encoded
            val pubB64 = b64UrlEnc.encodeToString(spkiBytes)
            val userId = MessageDigest.getInstance("SHA-256").digest(spkiBytes)
                .joinToString("") { "%02x".format(it) }
            val hashId = deriveHashId(userId)
            return ContactCardPayload(
                v = 1,
                id = userId,
                h = hashId,
                p = pubB64,
                n = name.ifBlank { username.ifBlank { "Vault User" } },
                u = username
            )
        }

        // Backwards compatibility with legacy JSON v1 QR codes
        val decoded = bytes.toString(Charsets.UTF_8)
        val payload = json.decodeFromString<ContactCardPayload>(decoded)
        require(payload.v == 1 && payload.id.isNotBlank() && payload.p.isNotBlank()) {
            "Unsupported or corrupted contact QR code"
        }
        return payload
    }

    fun exportEncryptedBackup(
        passphrase: String,
        contacts: List<BackupContactEntry>
    ): ByteArray {
        require(passphrase.length >= 4) { "Passphrase must be at least 4 characters" }
        val profile = getOrCreateProfile()
        val payload = VaultBackupPayload(
            v = 1,
            seedHex = profile.seedHex,
            fullName = profile.fullName,
            username = profile.username,
            contacts = contacts
        )
        val plaintext = json.encodeToString(payload).toByteArray(Charsets.UTF_8)
        val salt = ByteArray(16).also { secureRandom.nextBytes(it) }
        val key = deriveBackupKey(passphrase, salt)
        return try {
            val aad = BACKUP_MAGIC.toByteArray(Charsets.UTF_8)
            val encrypted = aesGcmCipher.encrypt(plaintext, key, aad)
            val out = ByteBuffer.allocate(4 + 1 + salt.size + 1 + encrypted.iv.size + encrypted.ciphertext.size)
            out.put(BACKUP_MAGIC.toByteArray(Charsets.UTF_8))
            out.put(salt.size.toByte()).put(salt)
            out.put(encrypted.iv.size.toByte()).put(encrypted.iv)
            out.put(encrypted.ciphertext)
            out.array()
        } finally {
            HkdfSha256.zeroize(key, plaintext)
        }
    }

    fun importEncryptedBackup(bytes: ByteArray, passphrase: String): Pair<OwnerProfileRecord, List<BackupContactEntry>> =
        synchronized(lock) {
            val buf = ByteBuffer.wrap(bytes)
            require(buf.remaining() > 24) { "Invalid backup file" }
            val magic = ByteArray(4).also { buf.get(it) }.toString(Charsets.UTF_8)
            require(magic == BACKUP_MAGIC) { "Unsupported VaultChat backup format" }
            val saltLen = buf.get().toInt() and 0xFF
            val salt = ByteArray(saltLen).also { buf.get(it) }
            val ivLen = buf.get().toInt() and 0xFF
            val iv = ByteArray(ivLen).also { buf.get(it) }
            val ct = ByteArray(buf.remaining()).also { buf.get(it) }

            val key = deriveBackupKey(passphrase, salt)
            val plain = try {
                aesGcmCipher.decrypt(
                    EncryptedPayload(ct, iv, BACKUP_MAGIC.toByteArray(Charsets.UTF_8)),
                    key
                )
            } catch (_: Throwable) {
                throw IllegalArgumentException("Wrong passphrase or corrupted backup file")
            } finally {
                HkdfSha256.zeroize(key)
            }
            val payload = json.decodeFromString<VaultBackupPayload>(plain.toString(Charsets.UTF_8))
            plain.fill(0)
            val seedBytes = hexToBytes(payload.seedHex)
            val profile = buildProfileFromSeed(seedBytes, payload.fullName, payload.username)
            cached = profile
            persistToDisk(profile)
            profile to payload.contacts
        }

    private fun buildProfileFromSeed(
        seedBytes: ByteArray,
        fullName: String,
        username: String
    ): OwnerProfileRecord {
        val phrase = encodeSeedToPhrase(seedBytes)
        val masterKey = stretchSeed(phrase)
        val (pubBytes, privBytes) = deriveDeterministicP256KeyPair(masterKey)
        HkdfSha256.zeroize(masterKey)
        val pubB64 = b64UrlEnc.encodeToString(pubBytes)
        val privB64 = b64UrlEnc.encodeToString(privBytes)
        HkdfSha256.zeroize(privBytes)

        val userId = MessageDigest.getInstance("SHA-256").digest(pubBytes)
            .joinToString("") { "%02x".format(it) }
        val hashId = deriveHashId(userId)
        val inboxTopic = deriveInboxTopic(userId, pubB64)
        return OwnerProfileRecord(
            fullName = fullName,
            username = username,
            userId = userId,
            hashId = hashId,
            ecPubBase64 = pubB64,
            ecPrivBase64 = privB64,
            inboxTopic = inboxTopic,
            seedHex = bytesToHex(seedBytes),
            recoveryPhrase = phrase
        )
    }

    private fun encodeSeedToPhrase(seedBytes: ByteArray): String =
        seedBytes.joinToString(" ") { b -> WORDLIST[b.toInt() and 0xFF] }

    private fun decodePhraseToSeed(phrase: String): ByteArray {
        val words = phrase.trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
        require(words.size == 12) { "Recovery phrase must be exactly 12 words (got ${words.size})" }
        return ByteArray(12) { i ->
            val idx = WORD_TO_INDEX[words[i]]
                ?: throw IllegalArgumentException("Unknown recovery word: '${words[i]}'")
            idx.toByte()
        }
    }

    private fun stretchSeed(phrase: String): ByteArray {
        val spec = PBEKeySpec(
            phrase.toCharArray(),
            "VaultChat_IdentitySeed_v1".toByteArray(Charsets.UTF_8),
            PBKDF2_ROUNDS,
            256
        )
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
    }

    private fun deriveBackupKey(passphrase: String, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(passphrase.toCharArray(), salt, PBKDF2_ROUNDS, 256)
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
    }

    /**
     * Deterministically derives a standard NIST P-256 (secp256r1) keypair from a 32-byte seed.
     * Identical across every reinstall and Android device with zero external crypto libraries.
     */
    private fun deriveDeterministicP256KeyPair(seed: ByteArray): Pair<ByteArray, ByteArray> {
        val params = AlgorithmParameters.getInstance("EC").apply {
            init(ECGenParameterSpec("secp256r1"))
        }
        val ecSpec = params.getParameterSpec(ECParameterSpec::class.java)
        val n = ecSpec.order
        val p = BigInteger(1, hexToBytes("FFFFFFFF00000001000000000000000000000000FFFFFFFFFFFFFFFFFFFFFFFF"))
        val a = p.subtract(BigInteger.valueOf(3))

        val hash = MessageDigest.getInstance("SHA-256").digest(
            "VaultChat_P256_v1|".toByteArray(Charsets.UTF_8) + seed
        )
        val d = BigInteger(1, hash).mod(n.subtract(BigInteger.ONE)).add(BigInteger.ONE)
        val q = scalarMultiply(ecSpec.generator, d, a, p)

        val kf = KeyFactory.getInstance("EC")
        val privKey = kf.generatePrivate(ECPrivateKeySpec(d, ecSpec)) as ECPrivateKey
        val pubKey = kf.generatePublic(ECPublicKeySpec(q, ecSpec)) as ECPublicKey
        return pubKey.encoded to privKey.encoded
    }

    private fun scalarMultiply(point: ECPoint, k: BigInteger, a: BigInteger, p: BigInteger): ECPoint {
        var result: ECPoint = ECPoint.POINT_INFINITY
        var addend: ECPoint = point
        for (i in 0 until k.bitLength()) {
            if (k.testBit(i)) {
                result = pointAdd(result, addend, a, p)
            }
            addend = pointAdd(addend, addend, a, p)
        }
        return result
    }

    private fun pointAdd(p1: ECPoint, p2: ECPoint, a: BigInteger, p: BigInteger): ECPoint {
        if (p1 == ECPoint.POINT_INFINITY) return p2
        if (p2 == ECPoint.POINT_INFINITY) return p1
        if (p1.affineX == p2.affineX) {
            if (p1.affineY != p2.affineY || p1.affineY.signum() == 0) {
                return ECPoint.POINT_INFINITY
            }
            // Point doubling
            val num = p1.affineX.pow(2).multiply(BigInteger.valueOf(3)).add(a).mod(p)
            val den = p1.affineY.multiply(BigInteger.valueOf(2)).modInverse(p)
            val lambda = num.multiply(den).mod(p)
            val rx = lambda.pow(2).subtract(p1.affineX.multiply(BigInteger.valueOf(2))).mod(p)
            val ry = lambda.multiply(p1.affineX.subtract(rx)).subtract(p1.affineY).mod(p)
            return ECPoint(rx, ry)
        }
        val num = p2.affineY.subtract(p1.affineY).mod(p)
        val den = p2.affineX.subtract(p1.affineX).mod(p).modInverse(p)
        val lambda = num.multiply(den).mod(p)
        val rx = lambda.pow(2).subtract(p1.affineX).subtract(p2.affineX).mod(p)
        val ry = lambda.multiply(p1.affineX.subtract(rx)).subtract(p1.affineY).mod(p)
        return ECPoint(rx, ry)
    }

    private fun persistToDisk(profile: OwnerProfileRecord) {
        runCatching {
            val raw = json.encodeToString(profile).toByteArray(Charsets.UTF_8)
            val sealed = masterKeyProvider.seal(raw)
            raw.fill(0)
            val buf = ByteBuffer.allocate(4 + sealed.iv.size + sealed.ciphertext.size)
            buf.putInt(sealed.iv.size).put(sealed.iv).put(sealed.ciphertext)
            storageFile.parentFile?.mkdirs()
            storageFile.writeBytes(buf.array())
        }
    }

    private fun loadFromDisk(): OwnerProfileRecord? {
        if (!storageFile.exists()) return null
        return runCatching {
            val buf = ByteBuffer.wrap(storageFile.readBytes())
            val ivLen = buf.int
            val iv = ByteArray(ivLen).also { buf.get(it) }
            val ct = ByteArray(buf.remaining()).also { buf.get(it) }
            val raw = masterKeyProvider.unseal(SealedData(ct, iv))
            val decoded = json.decodeFromString<OwnerProfileRecord>(raw.toString(Charsets.UTF_8))
            raw.fill(0)
            decoded
        }.getOrNull()
    }

    private fun bytesToHex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }
    private fun hexToBytes(hex: String): ByteArray {
        val len = hex.length / 2
        return ByteArray(len) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
    }
}
