package com.novainc.agt.intake

import com.google.gson.JsonObject
import com.novainc.agt.legs.PocketBaseLeg
import kotlinx.coroutines.runBlocking

/**
 * The intake door's desk seam: the four desk operations the
 * door needs, nothing more. The server speaks only to this
 * interface, so its tests run against a fake that keeps rows
 * in memory; production delegates to the PocketBase desk leg,
 * the same leg the job engine polls and the sync cycle writes.
 *
 * Every method is synchronous from the server's side (the
 * server is a plain socket server, one thread per connection)
 * and throws on a desk failure: the server turns a throw into
 * a 500 for that request and inserts nothing it cannot prove
 * landed.
 */
interface IntakeDesk {

    /** Insert one verified signed job row as pending and
     * return the desk row id the caller reads its result
     * through. */
    fun submitJob(
        hostId: String,
        kind: String,
        payload: JsonObject,
        signature: String
    ): String

    /** Read one job row back, status and result included, or
     * null when no row carries this id. */
    fun fetchJob(jobId: String): JsonObject?

    /** Insert one verified published spec row and return the
     * desk row id. */
    fun submitFeatureSpec(
        hostId: String,
        version: Long,
        body: JsonObject,
        signature: String,
        sha256: String
    ): String

    /** This device's host row (telemetry and last_seen), or
     * null when no sync cycle has written one yet. */
    fun fetchHost(deviceId: String): JsonObject?
}

/**
 * The production seam: every call delegates to the PocketBase
 * desk leg, blocking the calling connection thread on the
 * leg's own IO dispatcher, the same way the dashboard's
 * update walk blocks its request thread on runBlocking.
 */
class PocketBaseIntakeDesk(
    private val desk: PocketBaseLeg
) : IntakeDesk {

    override fun submitJob(
        hostId: String,
        kind: String,
        payload: JsonObject,
        signature: String
    ): String = runBlocking {
        val row = desk.submitJob(hostId, kind, payload, signature)
        row.get("id")?.takeIf { it.isJsonPrimitive }?.asString
            ?: throw IllegalStateException("Desk job insert returned no row id")
    }

    override fun fetchJob(jobId: String): JsonObject? = try {
        runBlocking { desk.fetchJob(jobId) }
    } catch (e: Exception) {
        // A missing row and an unreachable desk both read as
        // "no such job" at this door: the caller retries its
        // read on its own cadence either way, and the door
        // never invents a status for a row it could not read.
        null
    }

    override fun submitFeatureSpec(
        hostId: String,
        version: Long,
        body: JsonObject,
        signature: String,
        sha256: String
    ): String = runBlocking {
        val row = desk.submitFeatureSpec(hostId, version, body, signature, sha256)
        row.get("id")?.takeIf { it.isJsonPrimitive }?.asString
            ?: throw IllegalStateException("Desk spec insert returned no row id")
    }

    override fun fetchHost(deviceId: String): JsonObject? = runBlocking {
        desk.fetchHost(deviceId)
    }
}
