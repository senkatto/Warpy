package com.warpy.app.vpn

import com.warpy.app.data.parseProfilesJson
import com.warpy.app.data.serializeProfilesJson
import com.warpy.app.model.VpnProfile
import java.io.File
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

internal data class ProfileProbeRequest(
    val profiles: List<VpnProfile>,
    val indices: List<Int>,
    val id: String = UUID.randomUUID().toString(),
) {
    fun accepts(requestId: String, index: Int, currentProfiles: List<VpnProfile>): Boolean =
        requestId == id && index in indices &&
            profiles.getOrNull(index) == currentProfiles.getOrNull(index)

    fun writeSnapshot(directory: File): ByteArray {
        val key = ByteArray(KEY_BYTES).also(random::nextBytes)
        val nonce = ByteArray(NONCE_BYTES).also(random::nextBytes)
        val ciphertext = cipher(Cipher.ENCRYPT_MODE, key, nonce, id)
            .doFinal(serializeProfilesJson(profiles).toByteArray(Charsets.UTF_8))
        snapshotFile(directory, id).outputStream().use { output ->
            output.write(nonce)
            output.write(ciphertext)
        }
        return key
    }

    fun deleteSnapshot(directory: File) {
        snapshotFile(directory, id).delete()
    }

    companion object {
        private const val KEY_BYTES = 32
        private const val NONCE_BYTES = 12
        private const val TAG_BITS = 128
        private val random = SecureRandom()
        private val legacySnapshotName = Regex(
            "profile-probe-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\.json",
        )

        fun readSnapshot(directory: File, id: String, key: ByteArray): List<VpnProfile> {
            val file = snapshotFile(directory, id)
            return try {
                val payload = file.readBytes()
                require(payload.size >= NONCE_BYTES + TAG_BITS / Byte.SIZE_BITS)
                val nonce = payload.copyOfRange(0, NONCE_BYTES)
                val decoded = cipher(Cipher.DECRYPT_MODE, key, nonce, id)
                    .doFinal(payload, NONCE_BYTES, payload.size - NONCE_BYTES)
                parseProfilesJson(decoded.toString(Charsets.UTF_8)).getOrThrow()
            } finally {
                file.delete()
            }
        }

        fun deleteLegacySnapshots(directory: File) {
            directory.listFiles { file -> file.isFile && legacySnapshotName.matches(file.name) }
                ?.forEach { it.delete() }
        }

        private fun cipher(mode: Int, key: ByteArray, nonce: ByteArray, id: String): Cipher {
            require(key.size == KEY_BYTES)
            return Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, nonce))
                updateAAD(id.toByteArray(Charsets.UTF_8))
            }
        }

        private fun snapshotFile(directory: File, id: String): File {
            require(UUID.fromString(id).toString() == id)
            return File(directory, "profile-probe-$id.enc")
        }
    }
}
