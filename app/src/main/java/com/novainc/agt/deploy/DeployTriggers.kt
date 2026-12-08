package com.novainc.agt.deploy

import com.novainc.agt.core.Deployment
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * Deploy triggers (deploy platform, items 2, 3, 4 and 7): every
 * road that redeploys an existing git deployment when something
 * outside the phone says the code moved.
 *
 * The app serves no inbound HTTP listener of its own: the tunnel
 * routes each deployment's subdomain to that deployment's port,
 * and nothing in the app answers for the app itself. The one
 * inbound plane the app already has is the signed job plane, so
 * webhooks and pipeline hooks arrive as deploy_hook jobs on that
 * plane (signed by a trusted agent, as every job is) carrying a
 * per deployment hook token the app verifies here. Git auto
 * deploy needs no inbound path at all: the watcher below polls
 * the upstream head from inside the runtime's own cycle.
 *
 * Every trigger, whichever road it came by, lands in the same
 * place: DeploymentEngine.redeployGit through the existing
 * deploy path, and a trigger record on the deployment row,
 * written only after the redeploy lands.
 */
object DeployTriggers {

    /** Trigger source names recorded on the deployment record. */
    const val SOURCE_GIT_AUTO_DEPLOY = "git-auto-deploy"
    const val SOURCE_GITHUB_WEBHOOK = "github-webhook"
    const val SOURCE_GITLAB_WEBHOOK = "gitlab-webhook"
    const val SOURCE_DEPLOY_HOOK = "deploy-hook"
    /** The update all walk (deploy platform, item 21): a
     * recorded head that moved, redeployed by the walk. */
    const val SOURCE_UPDATE_ALL = "update-all"

    /**
     * The source name for a deploy_hook job: a payload that names
     * the provider whose webhook it carries is recorded under
     * that provider's webhook name when the provider matches the
     * deployment's own host, and as a plain deploy hook
     * otherwise. A label that does not match the deployment's
     * host is never recorded as that provider's webhook.
     */
    fun hookSourceName(deployment: Deployment, provider: String?): String {
        val ref = GitRemote.parse(deployment.source) ?: return SOURCE_DEPLOY_HOOK
        return when {
            provider == "github" && ref.isGitHub -> SOURCE_GITHUB_WEBHOOK
            provider == "gitlab" && !ref.isGitHub -> SOURCE_GITLAB_WEBHOOK
            else -> SOURCE_DEPLOY_HOOK
        }
    }

    /**
     * The deployment row after a landed trigger: the source and
     * the time recorded, and the upstream head advanced when the
     * trigger carried one, so the watcher does not redeploy the
     * same head a second time. Pure: the caller saves the row.
     */
    fun recordTrigger(
        deployment: Deployment,
        source: String,
        now: Long,
        head: String? = null
    ): Deployment = deployment.copy(
        lastTriggerSource = source,
        lastTriggerAt = now,
        gitHead = head?.takeIf { it.isNotBlank() } ?: deployment.gitHead
    )
}

/**
 * Per deployment deploy hook tokens. A token is minted on the
 * device, shown once, and never stored: the deployment record
 * carries only its SHA-256 hash. Verification is scoped by
 * construction: the presented token is checked against the one
 * hash on the one deployment the job names, so a token minted
 * for one deployment cannot fire another, and regenerating a
 * token (or clearing the hash) revokes the old one outright.
 */
object HookTokens {

    private const val TOKEN_BYTES = 32

    /** A fresh token: 256 bits of device randomness, URL safe. */
    fun generate(random: SecureRandom = SecureRandom()): String {
        val bytes = ByteArray(TOKEN_BYTES)
        random.nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    /** The stored form of a token: its SHA-256 as hex. */
    fun hash(token: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(token.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    /**
     * True only when the presented token hashes to the stored
     * hash. An empty stored hash means no hook is armed and
     * refuses everything; an empty presented token never
     * verifies. The comparison runs over the fixed length hex
     * forms through MessageDigest.isEqual, so it does not leak
     * how much of the hash matched.
     */
    fun verify(presented: String?, storedHash: String?): Boolean {
        val stored = storedHash?.takeIf { it.isNotBlank() } ?: return false
        val token = presented?.takeIf { it.isNotBlank() } ?: return false
        val presentedHash = hash(token)
        return MessageDigest.isEqual(
            presentedHash.toByteArray(Charsets.UTF_8),
            stored.toByteArray(Charsets.UTF_8)
        )
    }
}

/**
 * Git auto deployment: one watcher pass per runtime cycle over
 * the deployments that opted in. A deployment is checked when
 * its own poll interval has elapsed since its last recorded
 * check; the check time is recorded whether the fetch landed or
 * not, so a dead remote is retried on the interval, never
 * hammered on the cycle. The first sighting of a head only sets
 * the baseline. A redeploy fires only when a recorded head
 * actually moves, and the new head is recorded only after the
 * redeploy lands: a failed redeploy leaves the old head on the
 * record and is retried on the next interval.
 *
 * Storage and effects ride lambdas so the decision logic is
 * exercised directly in tests; the runtime wires the real store,
 * the real head fetcher and the real deploy path.
 */
class GitAutoDeployWatcher(
    private val loadDeployments: () -> List<Deployment>,
    private val saveDeployments: (List<Deployment>) -> Unit,
    private val fetchHead: suspend (GitRepoRef) -> String?,
    private val redeploy: suspend (deployment: Deployment, source: String) -> Unit
) {
    /**
     * One pass. Returns the ids redeployed. A deployment whose
     * fetch or redeploy fails never fails the pass for the rest.
     * Each deployment's outcome is saved as soon as it is known,
     * and the save merges only the watcher's own four fields
     * (last check, recorded head, last trigger source and time)
     * onto the freshest stored row, so a pass can never clobber
     * a status or any other field another component wrote while
     * the pass was running.
     */
    suspend fun checkOnce(now: Long = System.currentTimeMillis()): List<String> {
        val redeployed = mutableListOf<String>()
        for (d in loadDeployments()) {
            if (!isDue(d, now)) continue
            val ref = GitRemote.parse(d.source) ?: continue
            val head = try {
                fetchHead(ref)
            } catch (e: Exception) {
                null
            }
            val recorded = DeploymentEngine.storedGitHead(d)
            // The check happened, whatever its outcome: the
            // recorded check time throttles the next one.
            var fields = d.copy(lastGitCheckAt = now)
            when {
                head == null -> Unit // Failed check: time only.
                recorded.isEmpty() -> {
                    // First sighting: baseline, never a redeploy.
                    fields = fields.copy(gitHead = head)
                }
                !headMoved(recorded, head) -> Unit // No move.
                else -> {
                    try {
                        redeploy(d, DeployTriggers.SOURCE_GIT_AUTO_DEPLOY)
                        fields = DeployTriggers.recordTrigger(
                            fields, DeployTriggers.SOURCE_GIT_AUTO_DEPLOY, now, head
                        )
                        redeployed += d.id
                    } catch (e: Exception) {
                        // The old head stays on the record: the
                        // move is retried on the next interval
                        // instead of being silently dropped.
                    }
                }
            }
            mergeSave(fields)
        }
        return redeployed
    }

    /** Persist one deployment's trigger fields onto its freshest
     * stored row, leaving every other field exactly as stored. A
     * row that vanished mid pass (the deployment was removed) is
     * simply not written. */
    private fun mergeSave(fields: Deployment) {
        val fresh = loadDeployments().toMutableList()
        val i = fresh.indexOfFirst { it.id == fields.id }
        if (i < 0) return
        val cur = fresh[i]
        fresh[i] = cur.copy(
            lastGitCheckAt = fields.lastGitCheckAt,
            gitHead = fields.gitHead,
            lastTriggerSource = fields.lastTriggerSource,
            lastTriggerAt = fields.lastTriggerAt
        )
        saveDeployments(fresh)
    }

    companion object {
        /** Pure due check: a live git deployment with auto
         * deploy on, whose own interval has elapsed since its
         * last recorded check (or that has never been checked). */
        fun isDue(d: Deployment, now: Long): Boolean {
            if (d.deletedAt != null) return false
            if (d.kind != "git") return false
            if (!DeploymentEngine.storedAutoDeploy(d)) return false
            val last = DeploymentEngine.storedLastGitCheckAt(d)
            if (last <= 0L) return true
            val intervalMs = DeploymentEngine.storedGitPollSeconds(d) * 1000L
            return now - last >= intervalMs
        }

        /** Pure move check: a recorded head exists and the
         * upstream head differs from it. */
        fun headMoved(recordedHead: String, upstreamHead: String?): Boolean =
            recordedHead.isNotEmpty() && !upstreamHead.isNullOrEmpty() &&
                upstreamHead != recordedHead
    }
}

/**
 * The watcher's upstream read: one small API GET per check,
 * answered with the branch head SHA or null. Any failure (no
 * network, an error status, an error body) reads as null, which
 * the watcher treats as a failed check, never as a move.
 */
class GitHeadFetcher {
    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    suspend fun head(ref: GitRepoRef): String? = withContext(Dispatchers.IO) {
        try {
            val req = Request.Builder()
                .url(ref.headApiUrl())
                .header("Accept", "application/json")
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext null
                val body = resp.body?.string() ?: return@withContext null
                GitRemote.parseHeadSha(ref.isGitHub, body)
            }
        } catch (e: Exception) {
            null
        }
    }
}
