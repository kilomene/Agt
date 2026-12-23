package com.novainc.agt.features

import com.google.gson.JsonObject
import com.novainc.agt.agent.JobEngine
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest

/** Cache publication failed; the previously published state is intact. */
class FeatureCacheException(message: String) : Exception(message)

/** A spec recovered from the cache, fully re-verified at load. */
data class CachedSpec(
    val version: Long,
    val body: JsonObject,
    val signatureB64: String,
    val sha256Hex: String
)

/**
 * The versioned on-disk cache for accepted specs.
 *
 * Layout in the feature directory: immutable `spec-<version>.json`
 * files (at most two retained), `current.txt` holding one version
 * integer, `meta.json` holding the network watermark, and staged
 * `*.tmp` files.
 *
 * Publication is staged, synced and renamed, in that order: write the
 * versioned file's tmp, flush, fd.sync(), rename; then the pointer;
 * then the watermark. If a rename fails the publication aborts: there
 * is deliberately no direct-write fallback. The active spec file is
 * never deleted or renamed away before its replacement has landed.
 *
 * Startup recovery follows the ladder: the pointed version if it
 * re-verifies; otherwise the highest versioned file that re-verifies;
 * otherwise an empty feature set. Recovery may load a spec older than
 * the watermark and never lowers it. A file is loadable only if its
 * signature verifies against the main key at load time, its hash
 * matches, and its version and deviceId match its name and this
 * device, so a spec that was never accepted over the network can
 * never be loaded from cache.
 *
 * [verify] is injected (body, signatureB64) -> Boolean so the cache
 * stays independent of key storage; production passes
 * [FeatureVerifier.verifyMainOnly] bound to the main key.
 *
 * Read paths never throw: any corruption degrades to a lower rung of
 * the ladder or to an empty set, never to a crash.
 */
class FeatureCache(
    private val dir: File,
    private val deviceId: String,
    private val verify: (JsonObject, String) -> Boolean
) {
    private val watermarkLock = Any()
    private val verifiedWatermarkCache = mutableMapOf<String, Long?>()

    private fun specFile(version: Long) = File(dir, "spec-$version.json")
    private fun pointerFile() = File(dir, "current.txt")
    private fun metaFile() = File(dir, "meta.json")

    /**
     * Publish a fully verified and validated spec. Advances the
     * watermark to the spec's version. Throws [FeatureCacheException]
     * when any staged rename fails; earlier state is left untouched.
     */
    fun publish(body: JsonObject, signatureB64: String, sha256Hex: String): Long {
        val version = body.get("specVersion")?.takeIf {
            it.isJsonPrimitive && it.asJsonPrimitive.isNumber
        }?.asLong ?: throw FeatureCacheException("body has no specVersion")
        if (!dir.exists() && !dir.mkdirs()) {
            throw FeatureCacheException("cannot create feature cache directory")
        }
        val wrapper = JsonObject()
        wrapper.add("body", body)
        wrapper.addProperty("signature", signatureB64)
        wrapper.addProperty("sha256", sha256Hex)
        val bytes = JobEngine.canonicalJson(wrapper).toByteArray(Charsets.UTF_8)
        writeSyncedRename(File(dir, "spec-$version.json.tmp"), specFile(version), bytes)
        writeSyncedRename(
            File(dir, "current.txt.tmp"), pointerFile(),
            version.toString().toByteArray(Charsets.UTF_8)
        )
        // The watermark only ever moves forward (P2.7): publish
        // writes the max of the previous effective watermark and
        // the new version, never the new version alone, so a
        // republication or a crash window can never lower it.
        val meta = JsonObject()
        meta.addProperty("watermark", maxOf(watermark(), version))
        writeSyncedRename(
            File(dir, "meta.json.tmp"), metaFile(),
            JobEngine.canonicalJson(meta).toByteArray(Charsets.UTF_8)
        )
        prune()
        return version
    }

    /**
     * The accepted network watermark: the max of the persisted
     * meta value and the highest verified cached spec (P2.7).
     * Meta is only a cache of this value, never its authority: a
     * valid but stale meta (for example after a crash between the
     * spec rename and the meta rename in [publish]) must not lower
     * the effective watermark below a spec that was verified and
     * published, because consumers use the watermark as the
     * monotonic floor and a lowered floor reopens a rollback
     * window. Candidates are fully re-verified (signature, hash,
     * version, device), so an invalid file on disk can never raise
     * the watermark either.
     */
    fun watermark(): Long {
        var metaValue = 0L
        try {
            val f = metaFile()
            if (f.isFile) {
                val meta = StrictJson.parseObject(f.readText(Charsets.UTF_8))
                val w = meta.get("watermark")
                if (w != null && w.isJsonPrimitive && w.asJsonPrimitive.isNumber) {
                    metaValue = w.asLong
                }
            }
        } catch (e: Exception) {
            // Corrupt meta is ignored; reconstruction below decides.
        }
        val highestVerified = highestVerifiedVersion()
        return maxOf(metaValue, highestVerified)
    }


    /**
     * Highest verified cached version for watermark reads.
     *
     * Telemetry and feature polling ask for the watermark many
     * times in a dark hour. Repeating strict parse, canonical
     * serialization, hash proof and signature proof for the same
     * bytes each time was pure burn. The verdict cache is keyed by
     * the file name plus SHA256 of the exact bytes, so any changed
     * byte misses and earns the full proof again. Startup recovery
     * still calls [candidates] and re-verifies bodies in full.
     */
    private fun highestVerifiedVersion(): Long {
        val files = try {
            dir.listFiles { f -> SPEC_FILE.matches(f.name) } ?: emptyArray()
        } catch (e: Exception) {
            emptyArray()
        }
        var highest = 0L
        val liveKeys = mutableSetOf<String>()
        for (file in files) {
            val expected = SPEC_FILE.matchEntire(file.name)
                ?.groupValues?.get(1)?.toLongOrNull() ?: continue
            val verdict = try {
                if (!file.isFile || file.length() > MAX_CACHE_FILE_BYTES) {
                    null
                } else {
                    val bytes = file.readBytes()
                    val digest = MessageDigest.getInstance("SHA-256")
                        .digest(bytes)
                        .joinToString("") { "%02x".format(it) }
                    val key = file.name + ":" + digest
                    liveKeys += key
                    synchronized(watermarkLock) {
                        if (verifiedWatermarkCache.containsKey(key)) {
                            verifiedWatermarkCache[key]
                        } else {
                            val loaded = loadCandidateBytes(bytes, expected)
                            val version = loaded?.version
                            verifiedWatermarkCache[key] = version
                            version
                        }
                    }
                }
            } catch (e: Exception) {
                null
            }
            if (verdict != null && verdict > highest) highest = verdict
        }
        synchronized(watermarkLock) {
            verifiedWatermarkCache.keys.retainAll(liveKeys)
        }
        return highest
    }

    /** The version the pointer names, or null when missing/corrupt. */
    fun currentVersion(): Long? = try {
        val f = pointerFile()
        if (f.isFile) f.readText(Charsets.UTF_8).trim().toLongOrNull() else null
    } catch (e: Exception) {
        null
    }

    /** Load one versioned spec, re-verifying it; null when unusable. */
    fun loadVersion(version: Long): CachedSpec? {
        val f = specFile(version)
        if (!f.isFile) return null
        return loadCandidate(f, version)
    }

    /**
     * Startup recovery ladder: pointed version first, then the highest
     * versioned file that re-verifies. Null means an empty feature set.
     */
    fun loadStartup(): CachedSpec? {
        cleanupTmp()
        currentVersion()?.let { v ->
            loadVersion(v)?.let { return it }
        }
        return candidates().firstOrNull()
    }

    /**
     * Re-verifying specs in recovery order: the pointed version first
     * (when usable), then the rest highest first. This is the order
     * [loadStartup] and the host's load-time validation walk.
     */
    fun candidatesInRecoveryOrder(): List<CachedSpec> {
        val all = candidates()
        val pointed = currentVersion() ?: return all
        val head = all.firstOrNull { it.version == pointed } ?: return all
        return listOf(head) + all.filter { it.version != pointed }
    }

    /** All versioned specs that re-verify, highest version first. */
    fun candidates(): List<CachedSpec> {
        val files = try {
            dir.listFiles { f -> SPEC_FILE.matches(f.name) } ?: emptyArray()
        } catch (e: Exception) {
            emptyArray()
        }
        return files.mapNotNull { f ->
            val v = SPEC_FILE.matchEntire(f.name)?.groupValues?.get(1)?.toLongOrNull()
                ?: return@mapNotNull null
            loadCandidate(f, v)
        }.sortedByDescending { it.version }
    }

    private fun loadCandidate(file: File, expectedVersion: Long): CachedSpec? {
        return try {
            if (file.length() > MAX_CACHE_FILE_BYTES) return null
            loadCandidateBytes(file.readBytes(), expectedVersion)
        } catch (e: Exception) {
            null
        }
    }

    private fun loadCandidateBytes(
        bytes: ByteArray,
        expectedVersion: Long
    ): CachedSpec? {
        return try {
            if (bytes.size > MAX_CACHE_FILE_BYTES) return null
            val wrapper = StrictJson.parseObject(
                String(bytes, Charsets.UTF_8)
            )
            val body = wrapper.get("body")?.takeIf { it.isJsonObject }?.asJsonObject
                ?: return null
            val signature = wrapper.get("signature")?.takeIf {
                it.isJsonPrimitive && it.asJsonPrimitive.isString
            }?.asString ?: return null
            val sha = wrapper.get("sha256")?.takeIf {
                it.isJsonPrimitive && it.asJsonPrimitive.isString
            }?.asString ?: return null
            val version = body.get("specVersion")?.takeIf {
                it.isJsonPrimitive && it.asJsonPrimitive.isNumber
            }?.asLong ?: return null
            if (version != expectedVersion) return null
            val dev = body.get("deviceId")?.takeIf {
                it.isJsonPrimitive && it.asJsonPrimitive.isString
            }?.asString ?: return null
            if (dev != deviceId) return null
            if (!FeatureVerifier.hashMatches(body, sha)) return null
            if (!verify(body, signature)) return null
            CachedSpec(version, body, signature, sha)
        } catch (e: Exception) {
            null
        }
    }

    /** Retain the two highest versioned files; never the pointed one. */
    private fun prune() {
        try {
            val files = dir.listFiles { f -> SPEC_FILE.matches(f.name) } ?: return
            val byVersion = files.mapNotNull { f ->
                SPEC_FILE.matchEntire(f.name)?.groupValues?.get(1)?.toLongOrNull()
                    ?.let { it to f }
            }.sortedByDescending { it.first }
            val keep = byVersion.take(2).map { it.second }.toSet()
            val pointed = currentVersion()?.let { specFile(it) }
            for ((_, f) in byVersion) {
                if (f !in keep && f != pointed) f.delete()
            }
        } catch (e: Exception) {
            // Pruning is housekeeping; failure leaves extra files only.
        }
    }

    private fun cleanupTmp() {
        try {
            dir.listFiles { f -> f.name.endsWith(".tmp") }?.forEach { it.delete() }
        } catch (e: Exception) {
            // Ignored: staged files are never read.
        }
    }

    /** Write tmp, flush, sync, rename. No direct-write fallback. */
    private fun writeSyncedRename(tmp: File, target: File, bytes: ByteArray) {
        FileOutputStream(tmp).use { out ->
            out.write(bytes)
            out.flush()
            out.fd.sync()
        }
        if (!tmp.renameTo(target)) {
            tmp.delete()
            throw FeatureCacheException("rename failed for ${target.name}")
        }
    }

    companion object {
        private val SPEC_FILE = Regex("^spec-([0-9]+)\\.json$")
        private const val MAX_CACHE_FILE_BYTES = 512 * 1024
    }
}
