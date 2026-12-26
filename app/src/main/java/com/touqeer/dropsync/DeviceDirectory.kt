package com.touqeer.dropsync

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

internal data class DiscoveredDevice(
    val id: String,
    val name: String,
    val model: String,
    val address: String
) {
    override fun toString(): String = "$name · $model · $address"
}

internal data class TrustedDevice(
    val id: String,
    val name: String,
    val model: String,
    val address: String,
    val publicKey: String,
    val addedAt: Long
) {
    override fun toString(): String = "$name · $model\n$address"
}

internal object DeviceDirectory {
    private const val PREFS = "dropsync_devices"
    private const val DEVICES = "trusted"
    private const val KEY_ALIAS = "dropsync-device-identity"

    fun localId(): String = fingerprint(localKeyPair().public.encoded)

    fun localPublicKey(): String = Base64.getEncoder().encodeToString(localKeyPair().public.encoded)

    fun signFileRequest(name: String, size: Long, hash: ByteArray): ByteArray {
        val signer = Signature.getInstance("SHA256withECDSA")
        signer.initSign(localKeyPair().private)
        signer.update(fileRequestData(localId(), name, size, hash))
        return signer.sign()
    }

    fun isVerifiedTrustedSender(
        context: Context,
        id: String,
        name: String,
        size: Long,
        hash: ByteArray,
        signature: ByteArray
    ): Boolean {
        if (signature.isEmpty()) return false
        val device = trusted(context).firstOrNull { it.id == id } ?: return false
        return try {
            val encoded = Base64.getDecoder().decode(device.publicKey)
            if (fingerprint(encoded) != id) return false
            val publicKey = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(encoded))
            Signature.getInstance("SHA256withECDSA").run {
                initVerify(publicKey)
                update(fileRequestData(id, name, size, hash))
                verify(signature)
            }
        } catch (_: Exception) {
            false
        }
    }

    fun isValidPublicKey(id: String, encodedKey: String): Boolean = try {
        val bytes = Base64.getDecoder().decode(encodedKey)
        KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(bytes))
        fingerprint(bytes) == id
    } catch (_: Exception) {
        false
    }

    fun localName(context: Context): String =
        android.provider.Settings.Global.getString(context.contentResolver, "device_name")
            ?.takeIf(String::isNotBlank) ?: Build.MODEL.orEmpty().ifBlank { "Android device" }

    @Synchronized
    fun trusted(context: Context): List<TrustedDevice> {
        val saved = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(DEVICES, "[]")
            ?: "[]"
        return try {
            val array = JSONArray(saved)
            (0 until array.length()).mapNotNull { index ->
                val item = array.optJSONObject(index) ?: return@mapNotNull null
                TrustedDevice(
                    item.optString("id"),
                    item.optString("name"),
                    item.optString("model"),
                    item.optString("address"),
                    item.optString("publicKey"),
                    item.optLong("addedAt")
                ).takeIf { it.id.isNotBlank() }
            }
        } catch (_: org.json.JSONException) {
            emptyList()
        }
    }

    @Synchronized
    fun trust(context: Context, device: TrustedDevice) {
        val devices = trusted(context).filterNot { it.id == device.id }.toMutableList()
        devices.add(0, device)
        save(context, devices.take(100))
    }

    @Synchronized
    fun forget(context: Context, id: String) {
        save(context, trusted(context).filterNot { it.id == id })
    }

    private fun save(context: Context, devices: List<TrustedDevice>) {
        val array = JSONArray()
        devices.forEach { device ->
            array.put(JSONObject()
                .put("id", device.id)
                .put("name", device.name)
                .put("model", device.model)
                .put("address", device.address)
                .put("publicKey", device.publicKey)
                .put("addedAt", device.addedAt))
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(DEVICES, array.toString())
            .apply()
    }

    @Synchronized
    private fun localKeyPair(): KeyPair {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (!keyStore.containsAlias(KEY_ALIAS)) {
            KeyPairGenerator.getInstance("EC", "AndroidKeyStore").apply {
                initialize(
                    KeyGenParameterSpec.Builder(
                        KEY_ALIAS,
                        KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY
                    )
                        .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                        .setDigests(KeyProperties.DIGEST_SHA256)
                        .build()
                )
            }.generateKeyPair()
        }
        val publicKey = keyStore.getCertificate(KEY_ALIAS)?.publicKey
            ?: throw IllegalStateException("Could not retrieve device identity certificate")
        val privateKey = keyStore.getKey(KEY_ALIAS, null) as? java.security.PrivateKey
            ?: throw IllegalStateException("Could not retrieve device identity key")
        return KeyPair(publicKey, privateKey)
    }

    private fun fileRequestData(id: String, name: String, size: Long, hash: ByteArray): ByteArray =
        ByteArrayOutputStream().use { bytes ->
            DataOutputStream(bytes).use { output ->
                output.writeUTF("DROPSYNC-FILE-REQUEST-V1")
                output.writeUTF(id)
                output.writeUTF(name)
                output.writeLong(size)
                output.writeInt(hash.size)
                output.write(hash)
            }
            bytes.toByteArray()
        }

    private fun fingerprint(encodedKey: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(encodedKey)
            .joinToString("") { "%02x".format(it) }
}
