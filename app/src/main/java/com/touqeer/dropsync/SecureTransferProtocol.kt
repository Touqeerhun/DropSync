package com.touqeer.dropsync

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.Socket
import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PublicKey
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.security.KeyStore
import java.util.Base64
import javax.crypto.KeyGenerator
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

internal class SecureChannel private constructor(
    private val input: DataInputStream,
    private val output: DataOutputStream,
    private val sendKey: ByteArray,
    private val receiveKey: ByteArray,
    private val sendPrefix: ByteArray,
    private val receivePrefix: ByteArray
) {
    private var sendCounter = 0
    private var receiveCounter = 0

    @Synchronized
    fun send(payload: ByteArray) {
        require(payload.size <= MAX_FRAME) { "Secure frame is too large" }
        val encrypted = crypt(Cipher.ENCRYPT_MODE, sendKey, nonce(sendPrefix, sendCounter), sendCounter, payload)
        output.writeInt(encrypted.size)
        output.write(encrypted)
        output.flush()
        sendCounter = Math.incrementExact(sendCounter)
    }

    @Synchronized
    fun receive(): ByteArray {
        val length = input.readInt()
        if (length !in 16..MAX_FRAME + 16) throw SecurityException("Invalid secure frame")
        val encrypted = ByteArray(length)
        input.readFully(encrypted)
        val clear = crypt(Cipher.DECRYPT_MODE, receiveKey, nonce(receivePrefix, receiveCounter), receiveCounter, encrypted)
        receiveCounter = Math.incrementExact(receiveCounter)
        return clear
    }

    companion object {
        const val MAX_FRAME = 256 * 1024 + 64
        private const val PROTOCOL = "DROPSYNC3"
        private const val PBKDF2_ITERATIONS = 120_000

        fun client(socket: Socket, pin: String): SecureChannel {
            require(pin.matches(Regex("[0-9]{6,12}"))) { "Set a 6–12 digit pairing PIN on both devices" }
            val input = DataInputStream(socket.getInputStream())
            val output = DataOutputStream(socket.getOutputStream())
            if (input.readUTF() != PROTOCOL) throw SecurityException("Receiver needs the secure protocol")
            val pair = generateEphemeralKey()
            val clientPublic = pair.public.encoded
            output.writeInt(clientPublic.size)
            output.write(clientPublic)
            output.flush()
            val serverPublic = readBytes(input, 1024)
            val salt = readBytes(input, 32)
            if (salt.size != 16) throw SecurityException("Invalid pairing challenge")
            val transcript = clientPublic + serverPublic + salt
            val keys = deriveKeys(pair, serverPublic, salt, pin)
            output.write(hmac(keys.confirmationKey, "client".toByteArray() + transcript))
            output.flush()
            val serverProof = ByteArray(32)
            input.readFully(serverProof)
            val expected = hmac(keys.confirmationKey, "server".toByteArray() + transcript)
            if (!MessageDigest.isEqual(serverProof, expected)) throw SecurityException("Pairing PIN rejected")
            return SecureChannel(input, output, keys.clientToServer, keys.serverToClient, keys.clientPrefix, keys.serverPrefix)
        }

        fun server(socket: Socket, pin: String, context: Context): SecureChannel {
            require(pin.matches(Regex("[0-9]{6,12}"))) { "Configure a 6–12 digit pairing PIN in Control Center" }
            val store = context.getSharedPreferences("dropsync_pairing", Context.MODE_PRIVATE)
            val lockUntil = store.getLong("lock_until", 0L)
            if (System.currentTimeMillis() < lockUntil) throw SecurityException("Pairing temporarily locked after failed PIN attempts")

            val input = DataInputStream(socket.getInputStream())
            val output = DataOutputStream(socket.getOutputStream())
            output.writeUTF(PROTOCOL)
            output.flush()
            val clientPublic = readBytes(input, 1024)
            val pair = generateEphemeralKey()
            val serverPublic = pair.public.encoded
            val salt = ByteArray(16).also(SecureRandom()::nextBytes)
            output.writeInt(serverPublic.size)
            output.write(serverPublic)
            output.writeInt(salt.size)
            output.write(salt)
            output.flush()
            val transcript = clientPublic + serverPublic + salt
            val keys = deriveKeys(pair, clientPublic, salt, pin)
            val clientProof = ByteArray(32)
            input.readFully(clientProof)
            val expected = hmac(keys.confirmationKey, "client".toByteArray() + transcript)
            if (!MessageDigest.isEqual(clientProof, expected)) {
                val attempts = store.getInt("failed_attempts", 0) + 1
                store.edit()
                    .putInt("failed_attempts", if (attempts >= 5) 0 else attempts)
                    .putLong("lock_until", if (attempts >= 5) System.currentTimeMillis() + 15 * 60_000L else 0L)
                    .apply()
                throw SecurityException("Pairing PIN rejected")
            }
            output.write(hmac(keys.confirmationKey, "server".toByteArray() + transcript))
            output.flush()
            store.edit().remove("failed_attempts").remove("lock_until").apply()
            return SecureChannel(input, output, keys.serverToClient, keys.clientToServer, keys.serverPrefix, keys.clientPrefix)
        }

        private data class SessionKeys(
            val clientToServer: ByteArray,
            val serverToClient: ByteArray,
            val confirmationKey: ByteArray,
            val clientPrefix: ByteArray,
            val serverPrefix: ByteArray
        )

        private fun deriveKeys(pair: java.security.KeyPair, peerEncoded: ByteArray, salt: ByteArray, pin: String): SessionKeys {
            val peer = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(peerEncoded))
            val agreement = KeyAgreement.getInstance("ECDH")
            agreement.init(pair.private)
            agreement.doPhase(peer, true)
            val shared = agreement.generateSecret()
            val pinSpec = PBEKeySpec(pin.toCharArray(), salt, PBKDF2_ITERATIONS, 256)
            val pinKey = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(pinSpec).encoded
            pinSpec.clearPassword()
            val pseudorandomKey = hmac(salt, shared + pinKey)
            val material = hkdfExpand(pseudorandomKey, "DropSync secure transfer v3".toByteArray(), 88)
            shared.fill(0)
            pinKey.fill(0)
            pseudorandomKey.fill(0)
            return SessionKeys(
                material.copyOfRange(0, 32),
                material.copyOfRange(32, 64),
                material.copyOfRange(64, 72),
                material.copyOfRange(72, 80),
                material.copyOfRange(80, 88)
            )
        }

        private fun generateEphemeralKey() = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"), SecureRandom())
        }.generateKeyPair()

        private fun hkdfExpand(prk: ByteArray, info: ByteArray, length: Int): ByteArray {
            val result = ByteArray(length)
            var previous = ByteArray(0)
            var offset = 0
            var counter = 1
            while (offset < length) {
                previous = hmac(prk, previous + info + byteArrayOf(counter.toByte()))
                val count = minOf(previous.size, length - offset)
                previous.copyInto(result, offset, 0, count)
                offset += count
                counter++
            }
            return result
        }

        private fun hmac(key: ByteArray, value: ByteArray): ByteArray =
            Mac.getInstance("HmacSHA256").run {
                init(SecretKeySpec(key, "HmacSHA256"))
                doFinal(value)
            }

        private fun nonce(prefix: ByteArray, counter: Int): ByteArray =
            prefix + ByteBuffer.allocate(4).putInt(counter).array()

        private fun crypt(mode: Int, key: ByteArray, nonce: ByteArray, counter: Int, value: ByteArray): ByteArray {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
            cipher.updateAAD(ByteBuffer.allocate(4).putInt(counter).array())
            return cipher.doFinal(value)
        }

        private fun readBytes(input: DataInputStream, max: Int): ByteArray {
            val length = input.readInt()
            if (length !in 1..max) throw SecurityException("Invalid handshake data")
            return ByteArray(length).also(input::readFully)
        }
    }
}

internal object PairingPin {
    private const val KEY_ALIAS = "dropsync-pairing-pin"
    private const val PREFS = "dropsync_pairing"

    fun get(context: Context): String {
        val preferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val encrypted = preferences.getString("pin_ciphertext", null)
        if (encrypted != null) {
            val iv = Base64.getDecoder().decode(preferences.getString("pin_iv", ""))
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
            return cipher.doFinal(Base64.getDecoder().decode(encrypted)).toString(Charsets.UTF_8)
        }
        val legacyPin = preferences.getString("pin", "").orEmpty()
        if (legacyPin.isNotEmpty()) set(context, legacyPin)
        return legacyPin
    }

    fun set(context: Context, pin: String) {
        require(pin.matches(Regex("[0-9]{6,12}"))) { "PIN must contain 6–12 digits" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val encrypted = cipher.doFinal(pin.toByteArray(Charsets.UTF_8))
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("pin_iv", Base64.getEncoder().encodeToString(cipher.iv))
            .putString("pin_ciphertext", Base64.getEncoder().encodeToString(encrypted))
            .remove("pin")
            .apply()
    }

    private fun key(): java.security.Key {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (!keyStore.containsAlias(KEY_ALIAS)) {
            KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
                init(
                    KeyGenParameterSpec.Builder(
                        KEY_ALIAS,
                        KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                    )
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .setRandomizedEncryptionRequired(true)
                        .build()
                )
            }.generateKey()
        }
        return keyStore.getKey(KEY_ALIAS, null)
            ?: throw IllegalStateException("Could not retrieve pairing key from Android Keystore")
    }

    internal object ClipboardInbox {
        const val ACTION = "com.touqeer.dropsync.CLIPBOARD_PENDING"
        @Volatile var pendingText: String? = null
    }
}
