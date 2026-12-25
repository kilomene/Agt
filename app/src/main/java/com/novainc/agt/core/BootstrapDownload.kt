package com.novainc.agt.core

import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Base64

/**
 * The signed bootstrap download road.
 *
 * One universal APK stays small when the per CPU bootstrap
 * packs live on the release road instead of inside the APK:
 * the app detects its CPU, reads one signed manifest, picks
 * the entry for its own CPU, downloads that pack once with
 * resume, and refuses it unless the sha256 matches the
 * signed entry. The owner never picks a variant.
 *
 * Trust shape, same as the runtime and add-on roads: the
 * manifest carries a sha256 pin per pack and an Ed25519
 * signature over its canonical text, verified against the
 * pkg signing key baked into the build
 * (AgtConfig.BOOTSTRAP_MANIFEST_PUBLIC_KEY, the trusted.pub
 * key). That is not the Phoenix job key, which verifies
 * signed jobs and nothing here. The URL is
 * transport only. A manifest that does not verify, an entry
 * for another CPU, a version the build does not expect, a
 * non https URL or a checksum mismatch are all plain
 * refusals, and a refused pack is deleted, never installed.
 *
 * Offline is a plain state, not a failure spiral: the
 * partial file stays on disk, the message says the download
 * will resume, and the next attempt sends a Range request
 * from the byte it already holds.
 */
object BootstrapManifest {

    data class Entry(
        val abi: String,
        val version: String,
        val url: String,
        val sizeBytes: Long,
        val sha256: String
    )

    data class Manifest(
        val entries: List<Entry>,
        val signatureBase64: String
    ) {
        /** Canonical text the signature covers. Sorted by
         * ABI so signer and verifier agree byte for byte
         * whatever order the JSON carried. */
        fun canonicalText(): String = entries
            .sortedBy { it.abi }
            .joinToString("\n") { entry ->
                listOf(
                    entry.abi,
                    entry.version,
                    entry.url,
                    entry.sizeBytes.toString(),
                    entry.sha256.lowercase()
                ).joinToString(" ")
            }
    }

    sealed class Choice {
        data class Ready(val entry: Entry) : Choice()
        data class Refused(val message: String) : Choice()
    }

    private val SHA256_RE = Regex("^[0-9a-fA-F]{64}$")

    /**
     * Verify the manifest signature, then choose the entry
     * for [arch]. [verify] is the Ed25519 check against the
     * baked pkg manifest key in production and a fake in
     * tests.
     * [expectedVersion] is the bootstrap version this build
     * installs; a pack for another version is refused so a
     * stale or future pack can never half install.
     */
    fun choose(
        manifest: Manifest,
        arch: DeviceArch,
        expectedVersion: String,
        verify: (canonical: ByteArray, signature: ByteArray) -> Boolean
    ): Choice {
        val signature = try {
            Base64.getDecoder().decode(
                manifest.signatureBase64.trim()
            )
        } catch (e: Exception) {
            return Choice.Refused(
                "Bootstrap manifest signature is unreadable. " +
                    "Nothing was downloaded."
            )
        }
        val verified = try {
            verify(
                manifest.canonicalText().toByteArray(Charsets.UTF_8),
                signature
            )
        } catch (e: Exception) {
            false
        }
        if (!verified) {
            return Choice.Refused(
                "Bootstrap manifest signature did not verify " +
                    "against the pkg key in this build. " +
                    "Nothing was downloaded."
            )
        }
        val entry = manifest.entries.firstOrNull { it.abi == arch.abi }
            ?: return Choice.Refused(
                arch.notShippedMessage("Linux bootstrap")
                    ?: "Linux bootstrap is not published for " +
                        arch.abi + " yet."
            )
        if (entry.version != expectedVersion) {
            return Choice.Refused(
                "Bootstrap pack for " + arch.abi + " is version " +
                    entry.version + " and this build installs " +
                    expectedVersion + ". Update AGT, then retry."
            )
        }
        if (!entry.url.startsWith("https://")) {
            return Choice.Refused(
                "Bootstrap pack address for " + arch.abi +
                    " is not https. Nothing was downloaded."
            )
        }
        if (!SHA256_RE.matches(entry.sha256)) {
            return Choice.Refused(
                "Bootstrap pack for " + arch.abi +
                    " carries no valid checksum pin. " +
                    "Nothing was downloaded."
            )
        }
        if (entry.sizeBytes <= 0L ||
            entry.sizeBytes > MAX_PACK_BYTES
        ) {
            return Choice.Refused(
                "Bootstrap pack for " + arch.abi +
                    " names an impossible size. " +
                    "Nothing was downloaded."
            )
        }
        return Choice.Ready(entry)
    }

    /** Parse the manifest JSON the release road publishes.
     * Shape: {"entries":[{abi,version,url,sizeBytes,sha256}],
     * "signature":"base64"}. A malformed manifest is a
     * refusal in words, never a crash. */
    fun parse(json: String): Manifest? = try {
        val root = com.google.gson.JsonParser
            .parseString(json).asJsonObject
        val entries = root.getAsJsonArray("entries").map { item ->
            val obj = item.asJsonObject
            Entry(
                abi = obj.get("abi").asString,
                version = obj.get("version").asString,
                url = obj.get("url").asString,
                sizeBytes = obj.get("sizeBytes").asLong,
                sha256 = obj.get("sha256").asString
            )
        }
        Manifest(entries, root.get("signature").asString)
    } catch (e: Exception) {
        null
    }

    const val MAX_PACK_BYTES: Long = 400L * 1024 * 1024
}

/**
 * Resumable pack fetch with a transport seam. Production
 * rides HttpURLConnection with a Range header. Tests drive
 * fake transports through resume, range ignored, offline
 * and checksum refusal without a socket.
 */
class BootstrapDownloader(
    private val transport: Transport
) {
    fun interface Transport {
        /** Open [url] starting at byte [rangeStart]. Status
         * 206 means the range was honoured, 200 means the
         * server sent the whole file, 416 means the held
         * partial already covers the file. Throws on
         * network failure, which the caller reads as
         * offline with the partial kept. */
        fun open(url: String, rangeStart: Long): Response
    }

    class Response(
        val status: Int,
        val body: InputStream?
    )

    sealed class Result {
        data class Ready(val file: File) : Result()
        data class Refused(val message: String) : Result()

        /** Network dropped. The partial stays for resume. */
        data class Offline(val message: String, val heldBytes: Long) :
            Result()
    }

    /**
     * Fetch [entry] into [destDir] as <abi>.zip, resuming
     * from a held partial. The finished file is returned
     * only when its sha256 equals the signed pin. A
     * mismatch deletes the partial and refuses: a corrupt
     * or swapped pack is never handed to the installer,
     * and the next attempt starts clean instead of
     * resuming poisoned bytes.
     */
    fun fetch(
        entry: BootstrapManifest.Entry,
        destDir: File,
        onProgress: (heldBytes: Long, totalBytes: Long) -> Unit =
            { _, _ -> }
    ): Result {
        destDir.mkdirs()
        val dest = File(destDir, entry.abi + ".zip")
        val partial = File(destDir, entry.abi + ".zip.part")
        if (dest.isFile && sha256Of(dest) == entry.sha256.lowercase()) {
            return Result.Ready(dest)
        }
        if (partial.isFile && partial.length() > entry.sizeBytes) {
            partial.delete()
        }
        val held = if (partial.isFile) partial.length() else 0L
        if (held < entry.sizeBytes) {
            val response = try {
                transport.open(entry.url, held)
            } catch (e: Exception) {
                return Result.Offline(
                    "Bootstrap download could not reach the " +
                        "network. " + held + " of " +
                        entry.sizeBytes + " bytes are held and " +
                        "the download resumes from there when " +
                        "the network returns.",
                    held
                )
            }
            when (response.status) {
                206 -> appendBody(response, partial, entry, onProgress)
                    ?.let { return it }
                200 -> {
                    // Server ignored the range. Start clean
                    // rather than stitch two copies together.
                    partial.delete()
                    appendBody(response, partial, entry, onProgress)
                        ?.let { return it }
                }
                416 -> response.body?.close()
                else -> {
                    response.body?.close()
                    return Result.Offline(
                        "Bootstrap download answered HTTP " +
                            response.status + ". " + held +
                            " bytes are held and the download " +
                            "resumes on retry.",
                        held
                    )
                }
            }
        }
        if (!partial.isFile || partial.length() != entry.sizeBytes) {
            val nowHeld = if (partial.isFile) partial.length() else 0L
            return Result.Offline(
                "Bootstrap download stopped at " + nowHeld +
                    " of " + entry.sizeBytes + " bytes. " +
                    "It resumes from there on retry.",
                nowHeld
            )
        }
        val got = sha256Of(partial)
        if (got != entry.sha256.lowercase()) {
            partial.delete()
            return Result.Refused(
                "Bootstrap pack checksum did not match the " +
                    "signed manifest. The pack was deleted " +
                    "and nothing was installed. Retry the " +
                    "download."
            )
        }
        dest.delete()
        if (!partial.renameTo(dest)) {
            partial.copyTo(dest, overwrite = true)
            partial.delete()
        }
        return Result.Ready(dest)
    }

    /** Stream the body into the partial. Returns a terminal
     * result on offline or oversize, null when the stream
     * ended and the caller should judge completeness. */
    private fun appendBody(
        response: Response,
        partial: File,
        entry: BootstrapManifest.Entry,
        onProgress: (Long, Long) -> Unit
    ): Result? {
        val body = response.body ?: return Result.Offline(
            "Bootstrap download sent no body. It resumes on retry.",
            if (partial.isFile) partial.length() else 0L
        )
        return try {
            body.use { input ->
                java.io.FileOutputStream(partial, true).use { out ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        out.write(buffer, 0, read)
                        onProgress(partial.length(), entry.sizeBytes)
                        if (partial.length() > entry.sizeBytes) {
                            out.close()
                            partial.delete()
                            return Result.Refused(
                                "Bootstrap pack grew past its " +
                                    "signed size. It was deleted " +
                                    "and nothing was installed."
                            )
                        }
                    }
                }
            }
            null
        } catch (e: Exception) {
            Result.Offline(
                "Bootstrap download dropped mid stream. " +
                    (if (partial.isFile) partial.length() else 0L) +
                    " bytes are held and it resumes from there.",
                if (partial.isFile) partial.length() else 0L
            )
        }
    }

    companion object {
        fun sha256Of(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                }
            }
            return digest.digest()
                .joinToString("") { "%02x".format(it) }
        }

        /** Production transport: https only, Range resume,
         * redirects followed by the platform. */
        fun httpTransport(): Transport = Transport { url, rangeStart ->
            require(url.startsWith("https://")) {
                "bootstrap pack address is not https"
            }
            val conn = URL(url).openConnection() as HttpURLConnection
            conn.connectTimeout = 30_000
            conn.readTimeout = 180_000
            conn.instanceFollowRedirects = true
            if (rangeStart > 0L) {
                conn.setRequestProperty(
                    "Range", "bytes=" + rangeStart + "-"
                )
            }
            conn.connect()
            val status = conn.responseCode
            val body = if (status in 200..299) {
                conn.inputStream
            } else {
                try { conn.errorStream?.close() } catch (e: Exception) { }
                null
            }
            Response(status, body)
        }

        /** Fetch and parse the signed manifest. Null on any
         * network or shape failure; the caller states the
         * plain not published or offline words. */
        fun fetchManifest(url: String): BootstrapManifest.Manifest? =
            fetchManifestText(url)?.let { BootstrapManifest.parse(it) }

        /** Raw manifest text, so the caller can cache the
         * signed bytes beside the pack and reuse them
         * offline. Signature verification happens in
         * BootstrapManifest.choose on every use, cached
         * or fresh, so the cache carries no trust. */
        fun fetchManifestText(url: String): String? {
            if (!url.startsWith("https://")) return null
            return try {
                val conn = URL(url).openConnection()
                    as HttpURLConnection
                conn.connectTimeout = 30_000
                conn.readTimeout = 60_000
                conn.instanceFollowRedirects = true
                conn.connect()
                if (conn.responseCode !in 200..299) return null
                conn.inputStream.use {
                    it.readBytes().toString(Charsets.UTF_8)
                }
            } catch (e: Exception) {
                null
            }
        }
    }
}
