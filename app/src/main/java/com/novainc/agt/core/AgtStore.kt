package com.novainc.agt.core

import android.content.Context
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import java.io.File

/**
 * All AGT state that must survive a restart, kept as plain JSON files in
 * the app-private directory. No database, no placeholders: every record
 * here is written by real code and read back by real code.
 */
data class Deployment(
    val id: String,
    val name: String,
    val kind: String,
    val source: String,
    val command: String,
    val workdir: String,
    val env: Map<String, String> = emptyMap(),
    val port: Int = 0,
    val autoRestart: Boolean = true,
    val batteryGuard: Boolean = false,
    val status: String = "stopped",
    val createdAt: Long = System.currentTimeMillis(),
    // The deployment's unique subdomain slug under
    // novamail.store (its public address is the slug flattened
    // onto the domain: <slug>-agt.novamail.store), assigned once
    // at creation and never shared: two deployments with the
    // same name still get two different addresses. Empty on rows
    // written by older builds; DeploymentEngine.backfillSlugs()
    // fills those in at start.
    val slug: String = "",
    // The agent that owns this deployment: the verified signer
    // of the deploy job that created it, or empty for one the
    // owner created on the phone itself. Ownership decides whose
    // vault may inject secrets into it (per-agent Vault rule):
    // a deployment only ever receives secrets from its owner's
    // vault. Null on rows written before the vault existed; every
    // read goes through DeploymentEngine.storedOwner.
    val owner: String? = "",
    // The NAMES of the vault secrets this deployment receives at
    // start, never values: the values live only in the owner's
    // vault and are injected into the process environment by the
    // supervisor at start. Null on rows written before the vault
    // existed; every read goes through
    // DeploymentEngine.storedSecrets.
    val secrets: List<String>? = emptyList(),
    // Grammar generation 2 soft delete: the epoch millis at which
    // this deployment was soft-deleted, or null when it is live.
    // A soft-deleted deployment is stopped, hidden from every
    // list and excluded from sync and restore; it is purged for
    // real (the pre-gen2 delete path) when its restore window
    // expires or the owner purges it from Settings. Null on rows
    // written before soft delete existed, which reads correctly
    // through Gson because the field is nullable.
    val deletedAt: Long? = null,
    // The restore window in days chosen when this deployment was
    // soft-deleted (1 to 30, grammar generation 2). Nullable for
    // the same Gson reason as deletedAt; null reads as the
    // default window of 7 days.
    val deletedWindowDays: Int? = null,
    // Deploy triggers (deploy platform, items 2, 3, 4 and 7): the
    // git branch this deployment tracks, when its source URL did
    // not name one. Null on rows written before triggers existed;
    // every read goes through DeploymentEngine.storedGitBranch,
    // which falls back to the branch named in the source URL and
    // then to the host default.
    val gitBranch: String? = null,
    // True when the git auto deploy watcher covers this
    // deployment: it polls the upstream head on its own interval
    // and redeploys through the existing deploy path when the
    // head moves. Null on older rows, which reads as off.
    val autoDeploy: Boolean? = null,
    // The upstream head commit the watcher last recorded for
    // this deployment. Empty until the watcher's first sighting,
    // which only sets the baseline: a redeploy needs a recorded
    // head that then moves.
    val gitHead: String? = null,
    // When the watcher last checked the upstream head, epoch
    // millis. Recorded on every check, landed or failed, so the
    // per deployment poll interval throttles retries too.
    val lastGitCheckAt: Long? = null,
    // This deployment's own poll interval for the watcher, in
    // seconds. Null reads as the default in
    // DeploymentEngine.storedGitPollSeconds; the value is
    // clamped there so no row can make the watcher hammer a
    // remote.
    val gitPollSeconds: Int? = null,
    // The SHA-256 hex of this deployment's deploy hook token.
    // The token itself is shown once when it is minted and is
    // never stored anywhere; only this hash lives on the record.
    // A deploy_hook job whose token hashes to anything else is
    // refused and the refusal is logged. Null or empty means no
    // hook is armed for this deployment.
    val hookTokenHash: String? = null,
    // The last trigger that redeployed this deployment: one of
    // the DeployTriggers source names (git auto deploy, a GitHub
    // or GitLab webhook, a deploy hook), with lastTriggerAt.
    // Recorded only after a redeploy actually lands, so the
    // timeline never claims a trigger that failed.
    val lastTriggerSource: String? = null,
    val lastTriggerAt: Long? = null,
    // Environment profiles (deploy platform, item 8): named sets
    // of environment values this deployment can run under. The
    // three standard names (development, staging, production)
    // are always available; any other name stored here is a
    // profile defined on this deployment. Values live only here
    // and in the process environment at start: they are never
    // written to a log or a job result. Null on rows written
    // before profiles existed; every read goes through
    // EnvProfiles.storedProfiles.
    val envProfiles: Map<String, Map<String, String>>? = null,
    // The one active profile's name, or null or blank for no
    // profile: the deployment then runs on its record env alone,
    // exactly as it did before profiles existed. Exactly one
    // profile is active at a time by construction: this single
    // field is the whole state.
    val activeProfile: String? = null,
    // The last profile switch: when it landed and who made it
    // (the verified signer of the profile_switch job, or the
    // local source of an on-phone switch). Recorded on every
    // switch so the timeline can show it later. The switch note
    // in the deployment log carries the profile name and the
    // source only, never a profile value.
    val profileSwitchedAt: Long? = null,
    val profileSwitchedBy: String? = null,
    // Desired state, kept apart from the observed status.
    // True means this deployment is meant to be up: the
    // supervisor watcher, the watchdog reconciler and the
    // service restore all heal toward it. False means a
    // deliberate stop or a RAM reliever rest, which no
    // automatic road may fight. Null on rows written before
    // this field existed; every read goes through
    // ProcessSupervisor.storedDesiredRunning, which derives
    // the legacy meaning from the stored status once. The
    // split exists because status alone erased desire: a
    // start that failed after its internal stop wrote
    // stopped, and every automatic road then read the
    // deployment as deliberately stopped forever.
    val desiredRunning: Boolean? = null
)

/**
 * One instance group (deploy platform, item 12): several
 * deployments registered as instances of one service, fronted by
 * one local balancer listener on the group's public port (the
 * port the tunnel routes the group's slug to). The group record
 * is the membership's home: the group name, its unique slug, the
 * public port and the ordered instance list all live here, so a
 * timeline can show the group's whole state from the records.
 * The balancer itself holds no state worth persisting: it reads
 * this record (and the supervisor's live process state) fresh
 * for every connection.
 */
data class InstanceGroup(
    val id: String,
    val name: String,
    // The group's unique subdomain slug under novamail.store,
    // assigned once at creation from the same slug space as
    // deployments, so a group address and a deployment address
    // can never collide. Empty on a row written by a build from
    // before the slug was recorded; every read goes through
    // InstanceGroups.storedSlug.
    val slug: String = "",
    // The local port the group's balancer listens on: the one
    // public port the tunnel routes the group's slug to. The
    // instances keep their own ports behind it.
    val publicPort: Int = 0,
    // The member deployment ids, in rotation order. Null on
    // rows written before membership existed; every read goes
    // through InstanceGroups.storedInstances.
    val instanceIds: List<String>? = emptyList(),
    // The agent that owns this group: the verified signer of
    // the group_create job, or empty for a group created on the
    // phone itself. The ownership gate for group jobs reads it
    // through InstanceGroups.storedOwner, with the same Gson
    // tolerance as Deployment.owner.
    val owner: String? = "",
    val createdAt: Long = System.currentTimeMillis(),
    // The last membership change: when it landed and who made
    // it (the verified signer of the group job, or a local
    // source name). Recorded on every change so the timeline
    // can show it later. Null on rows written before the stamps
    // existed.
    val updatedAt: Long? = null,
    val updatedBy: String? = null
)

data class ProcessRecord(
    val id: String,
    val deploymentId: String,
    val name: String,
    val command: String,
    val pid: Long = 0,
    val startedAt: Long = System.currentTimeMillis(),
    // Kernel start identity of the recorded pid, read from
    // the proc stat file at spawn. The RAM reliever matches
    // pid plus this value before it ever sheds a deployment,
    // so a reused pid can never be taken for the recorded
    // process. Zero means the record predates this field or
    // the read failed, and the reliever treats that as doubt.
    val startTicks: Long = 0,
    val restarts: Int = 0,
    // Records written before the status was derived from uptime have
    // no honest default to inherit: a record that does not say is
    // starting, never running.
    val status: String = "starting",
    val logPath: String = "",
    // The agent that owns the deployment this process runs, copied
    // from Deployment.owner at start (remediation P0.7). Null or
    // empty means the phone owner: rows written before this field
    // existed read back null through Gson, and every read goes
    // through AgentOwnership.ownerOf for that tolerance.
    val owner: String? = ""
)

data class JobFeedEntry(
    val id: String,
    val kind: String,
    val status: String,
    val summary: String,
    val at: Long = System.currentTimeMillis(),
    // The trusted agent whose verified signature sent this job
    // (multi-agent trust: "phoenix" for the main agent, the fleet
    // agent's id for an agent-signed job). Empty on entries written
    // before attribution existed and on jobs that never verified;
    // every read goes through AgentTrust.feedAgentOf for the same
    // Gson reason as DeploymentEngine.storedSlug.
    val agent: String = ""
)

/**
 * One trusted signing key on this host. The MAIN entry is the main
 * agent (Phoenix); AGENT entries are the other agents the owner has
 * admitted, each with its own Ed25519 key, each able to deploy and
 * run jobs that are attributed to it, and each revocable without
 * touching the main agent's trust.
 */
data class AgentKey(
    val agentId: String = "",
    val publicKey: String = "",
    val role: String = ROLE_AGENT,
    val addedAt: Long = 0L
) {
    companion object {
        const val ROLE_MAIN = "MAIN"
        const val ROLE_AGENT = "AGENT"
    }
}

data class AgtSettings(
    val deviceId: String = "",
    val devicePublicKey: String = "",
    val phoenixPublicKey: String = "",
    // The trusted agents admitted to this host. Null in settings
    // files written before multi-agent trust existed: Gson does not
    // apply the Kotlin default on those files, so the field is
    // declared nullable and every read goes through
    // AgentTrust.storedAgents, which also performs the first-load
    // migration of the legacy phoenixPublicKey into a MAIN entry.
    // The phoenixPublicKey field itself stays, kept in sync with
    // the MAIN entry by AgentTrust.synced on every save.
    val agents: List<AgentKey>? = null,
    val pairingCode: String = "",
    // The agentId the outstanding pairing code was minted for, or
    // empty when the code is a main-agent (Phoenix) bootstrap code.
    // One outstanding code at a time, as before: minting a code for
    // an agent replaces any code already showing.
    val pairingAgentId: String = "",
    val tunnelToken: String = "",
    val firebaseToken: String = "",
    // The last firebaseToken value that completed a full presence
    // cycle, persisted by FirebaseLeg the moment it is proven. The
    // in-memory proof alone died with the process, so a restart
    // after a network drop read the key as unproven and the
    // firebaseKeySet flag latched false; the persisted copy lets
    // hasUsableKey() stay honest across restarts. Empty until a
    // token first proves itself.
    val provenFirebaseToken: String = "",
    val supabaseAnonKey: String = "",
    val fcmToken: String = "",
    val rootfsVersion: String = "",
    val linuxReady: Boolean = false,
    // Tunnel edge protocol choice: quic or http2. Null on
    // rows written before the setting existed, which reads
    // as quic, the default. Nothing flips this on its own;
    // only the owner choice in Settings writes it.
    val tunnelProtocol: String? = null,
    // Per protocol measurement counters, encoded by
    // TunnelPlan.ProtocolStats. Drops and reconnect waits
    // per protocol, persisted so the protocol choice can
    // be judged from evidence. Null until first measured.
    val tunnelStatsQuic: String? = null,
    val tunnelStatsHttp2: String? = null,
    // Node self activation state. All nullable because settings
    // files written before activation existed carry none of
    // these fields, and Gson does not apply Kotlin defaults on
    // those files. nodeTunnelToken and nodeTunnelHostname are
    // this node's own tunnel, issued by the automatic Phoenix
    // provisioner and preferred over the shared baked tunnel
    // the moment they land. nodeFamilyId names the family this
    // node activated into. activationInvite holds one signed
    // family invite waiting to be presented, cleared once
    // active. activationBootstrap is a legacy field from the
    // first node road, cleared the moment activation lands so
    // no standing shared secret survives on the phone.
    val nodeTunnelToken: String? = null,
    val nodeTunnelHostname: String? = null,
    val nodeFamilyId: String? = null,
    val activationState: String? = null,
    val activationInvite: String? = null,
    val activationBootstrap: String? = null,
    // The mother phone fingerprint this node pinned at Join
    // fleet. A later enrollment code from any other mother is
    // refused on this phone before provisioning is even
    // asked. Public identity only, never a secret.
    val activationMotherFingerprint: String? = null,
    // The mother public key this node learned from its
    // enrollment code, raw 32 bytes in base64. It pins the
    // mother identity this phone enrolled under, so a later
    // code from another mother is refused here. Provisioning
    // answers themselves are signed by Phoenix and verified
    // against the baked Phoenix trust key. Public identity
    // only, never a secret. Null until an enrollment code is
    // accepted on this phone, and null on settings files
    // written before this field.
    val activationMotherPublicKey: String? = null,
    // Enrollment nonces this phone already spent, comma joined
    // and capped by the activation client. A scanned code that
    // repeats one is refused locally. The provisioner burn
    // stays the global replay guard across phones.
    val activationUsedInviteNonces: String? = null,
    // Legacy mother role marker from the mother local gate
    // road. Automatic provisioning needs no owner entered
    // secret on any phone, so nothing sets this in the
    // delivered Universal road any more. It only tells the
    // activation loop this phone already stands as a mother
    // and must not register itself as a fleet member. Null
    // on older settings files and on fleet phones.
    val motherGateEnabled: Boolean? = null,
    // Automatic provisioning credential key, generated once on
    // this phone. The private half is P256 PKCS8 base64 and
    // the public half is SPKI base64. The public half rides
    // inside the signed provisioning request and the Phoenix
    // provisioner seals this node Firebase token and tunnel
    // token to it, so the shared jobs table never holds a
    // readable fleet secret. The private half never leaves
    // this phone. Null until the first provisioning request
    // and on settings files written before these fields.
    val fleetCredentialPrivateKey: String? = null,
    val fleetCredentialPublicKey: String? = null,
    // The one provisioning job this phone is waiting on, with
    // the request nonce it signed. Persisted the moment the
    // job lands in the jobs intake, so a restart resumes
    // polling the same job instead of filing a duplicate
    // request, and the answer nonce check still binds to the
    // original request. Both clear together when the job
    // finishes, fails, or vanishes.
    val fleetProvisionJobId: String? = null,
    val fleetProvisionNonce: String? = null,
    // Universal APK device profile. deviceProfileSeen turns
    // true when the owner has seen the first launch
    // detection surface on a fresh phone; null on older
    // settings files, and an already installed Linux layer
    // never waits on it. deviceProfileOverride is the owner
    // profile choice from Settings: lite, small, full, or
    // null for automatic from detected RAM.
    val deviceProfileSeen: Boolean? = null,
    val deviceProfileOverride: String? = null
)

class AgtStore(context: Context) {
    private val gson = Gson()
    private val dir = File(context.filesDir, "agt").apply { mkdirs() }
    companion object {
        /** One lock for settings.json across every AgtStore instance
         * in the process: the runtime, the job engine, the Firebase
         * leg and the messaging service each hold their own store,
         * so an instance monitor cannot serialize them against each
         * other. All settings reads, writes and atomic updates take
         * this lock. */
        private val SETTINGS_LOCK = Any()

        /** One lock for deployments.json across every store
         * instance, the same discipline as settings. Desire,
         * status, profile and trigger writers all ride it, so
         * no writer can clobber another with a stale whole
         * list save. */
        private val DEPLOYMENTS_LOCK = Any()

        /** Stamp keyed parse cache, shared across store
         * instances. A load is a stat check while the file
         * stands still and a parse only when it moved. This
         * is the broadest power diet cut: telemetry, sync,
         * watchers and instruments all load these files.
         * The stamp is the pair of modification time and
         * size, kept as a pair so no arithmetic packing can
         * make two different files share one stamp. */
        private data class FileStamp(
            val modifiedMs: Long,
            val sizeBytes: Long
        )

        private val PARSE_CACHE =
            HashMap<String, Pair<FileStamp, Any>>()

        /**
         * The safe id pattern for every externally supplied id that
         * becomes a path segment (remediation P0.8): letters,
         * digits, dash, underscore and dot, never a leading dot, no
         * separators, and no dot-dot segment anywhere. Deployment
         * ids are UUIDs and process ids follow the same shape.
         */
        private val SAFE_ID = Regex("""[A-Za-z0-9][A-Za-z0-9._-]*""")

        fun isSafeId(id: String): Boolean =
            id.isNotEmpty() && SAFE_ID.matches(id) && !id.contains("..")

        /** Refuse an unsafe id BEFORE any path is built from it. */
        fun requireSafeId(id: String) {
            require(isSafeId(id)) { "unsafe id: $id" }
        }

        /**
         * Join one validated name under a root and re-check the
         * canonical result at use time: the returned file is the
         * canonical file and is provably inside the canonical root.
         */
        fun safeJoin(root: File, name: String): File {
            requireSafeId(name)
            val rootCanonical = root.canonicalFile
            val joined = File(rootCanonical, name).canonicalFile
            require(
                joined.path == rootCanonical.path ||
                    joined.path.startsWith(rootCanonical.path + File.separator)
            ) { "path escapes its root: $name" }
            return joined
        }
    }

    private val settingsFile = File(dir, "settings.json")
    private val deploymentsFile = File(dir, "deployments.json")
    private val groupsFile = File(dir, "groups.json")
    private val processesFile = File(dir, "processes.json")
    private val jobsFile = File(dir, "jobs.json")

    /** Atomic file replace: write beside the target, then
     * rename over it. A torn write can never leave a half
     * file for the next load to read as empty. */
    private fun writeAtomic(file: File, text: String) {
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(file)) {
            file.writeText(text)
            tmp.delete()
        }
        synchronized(PARSE_CACHE) { PARSE_CACHE.remove(file.absolutePath) }
    }

    private fun stampOf(file: File): FileStamp? =
        if (file.exists()) {
            FileStamp(file.lastModified(), file.length())
        } else {
            null
        }

    private fun cachePut(file: File, value: Any) {
        val stamp = stampOf(file) ?: return
        cachePut(file, stamp, value)
    }

    /** Cache under the stamp read before the parse, so a
     * file that moved during the parse never lends its
     * new stamp to the older parsed content. The next
     * load sees the stamp differ and parses again. */
    private fun cachePut(file: File, stamp: FileStamp, value: Any) {
        synchronized(PARSE_CACHE) {
            PARSE_CACHE[file.absolutePath] = stamp to value
        }
    }

    private fun cacheEvict(file: File) {
        synchronized(PARSE_CACHE) {
            PARSE_CACHE.remove(file.absolutePath)
        }
    }

    fun loadSettings(): AgtSettings = synchronized(SETTINGS_LOCK) { loadSettingsLocked() }

    private fun loadSettingsLocked(): AgtSettings {
        val stamp = stampOf(settingsFile)
        if (stamp == null) {
            cacheEvict(settingsFile)
            return AgtSettings()
        }
        synchronized(PARSE_CACHE) {
            val hit = PARSE_CACHE[settingsFile.absolutePath]
            if (hit != null && hit.first == stamp) {
                return copyOf(hit.second as AgtSettings)
            }
        }
        return try {
            val raw = gson.fromJson(settingsFile.readText(), AgtSettings::class.java)
                ?: return AgtSettings()
            // First-load migration for multi-agent trust: a legacy
            // phoenixPublicKey becomes the MAIN agent entry, and the
            // two views of the main key are kept in sync. Persisted
            // once, here, so the file on disk carries the agents
            // list from then on; later loads find it already synced
            // and write nothing.
            val synced = com.novainc.agt.agent.AgentTrust.synced(raw)
            if (synced != raw) {
                // The save below refreshes the cache with
                // the stamp of the file it just wrote.
                saveSettingsLocked(synced)
            } else {
                cachePut(settingsFile, stamp, synced)
            }
            copyOf(synced)
        } catch (e: Exception) {
            AgtSettings()
        }
    }

    fun saveSettings(s: AgtSettings) {
        synchronized(SETTINGS_LOCK) { saveSettingsLocked(s) }
    }

    /** A caller owned copy of a cached settings value.
     * The agents list is copied too, so no caller can
     * mutate the cached list and poison later loads. */
    private fun copyOf(s: AgtSettings): AgtSettings =
        s.copy(agents = s.agents?.toList())

    private fun saveSettingsLocked(s: AgtSettings) {
        // Every write passes through the trust sync, so no caller
        // can persist a settings copy whose agents list and legacy
        // phoenixPublicKey disagree about the main agent's key.
        val synced = com.novainc.agt.agent.AgentTrust.synced(s)
        writeAtomic(settingsFile, gson.toJson(synced))
        cachePut(settingsFile, synced)
    }

    /**
     * Apply one change to the settings atomically: load, transform
     * and save under the one process-wide settings lock, so two
     * writers on different threads can never lose each other's
     * change. Every load-modify-save of settings must go through
     * here: a bare loadSettings + copy + saveSettings sequence is
     * a lost-update race (proven on a phone 2026-11-16: an
     * agent_add saved by the job engine vanished when the Firebase
     * leg's proven-token save, loaded moments earlier, landed
     * after it; the revoke that followed read "no such agent").
     * A transform that returns its input unchanged writes nothing.
     * Returns the settings as persisted (post-sync).
     */
    fun updateSettings(transform: (AgtSettings) -> AgtSettings): AgtSettings =
        synchronized(SETTINGS_LOCK) {
            val current = loadSettingsLocked()
            val updated = transform(current)
            if (updated !== current) saveSettingsLocked(updated)
            com.novainc.agt.agent.AgentTrust.synced(updated)
        }

    fun loadDeployments(): MutableList<Deployment> =
        synchronized(DEPLOYMENTS_LOCK) { loadDeploymentsLocked() }

    private fun loadDeploymentsLocked(): MutableList<Deployment> {
        val stamp = stampOf(deploymentsFile)
        if (stamp == null) {
            cacheEvict(deploymentsFile)
            return mutableListOf()
        }
        synchronized(PARSE_CACHE) {
            val hit = PARSE_CACHE[deploymentsFile.absolutePath]
            if (hit != null && hit.first == stamp) {
                @Suppress("UNCHECKED_CAST")
                return ArrayList(hit.second as List<Deployment>)
            }
        }
        return try {
            val type = object : TypeToken<MutableList<Deployment>>() {}.type
            val parsed: MutableList<Deployment> =
                gson.fromJson(deploymentsFile.readText(), type) ?: mutableListOf()
            synchronized(PARSE_CACHE) {
                PARSE_CACHE[deploymentsFile.absolutePath] =
                    stamp to ArrayList(parsed)
            }
            ArrayList(parsed)
        } catch (e: Exception) {
            // A corrupt deployments file is preserved for
            // recovery, never silently read as no deployments
            // and then overwritten by the next save.
            try {
                val kept = File(dir, "deployments.json.corrupt")
                if (!kept.exists()) deploymentsFile.copyTo(kept)
            } catch (ignored: Exception) {
            }
            mutableListOf()
        }
    }

    fun saveDeployments(list: List<Deployment>) {
        synchronized(DEPLOYMENTS_LOCK) {
            writeAtomic(deploymentsFile, gson.toJson(list))
        }
    }

    /** Atomic deployment update: load, transform and save
     * under the one process wide lock. Every desire, status
     * and profile writer rides here. */
    fun updateDeployments(
        transform: (MutableList<Deployment>) -> Unit
    ): MutableList<Deployment> = synchronized(DEPLOYMENTS_LOCK) {
        val list = loadDeploymentsLocked()
        transform(list)
        writeAtomic(deploymentsFile, gson.toJson(list))
        list
    }

    @Synchronized
    fun loadGroups(): MutableList<InstanceGroup> {
        if (!groupsFile.exists()) return mutableListOf()
        return try {
            val type = object : TypeToken<MutableList<InstanceGroup>>() {}.type
            gson.fromJson(groupsFile.readText(), type) ?: mutableListOf()
        } catch (e: Exception) {
            mutableListOf()
        }
    }

    @Synchronized
    fun saveGroups(list: List<InstanceGroup>) {
        groupsFile.writeText(gson.toJson(list))
    }

    @Synchronized
    fun loadProcesses(): MutableList<ProcessRecord> {
        val stamp = stampOf(processesFile)
        if (stamp == null) {
            cacheEvict(processesFile)
            return mutableListOf()
        }
        synchronized(PARSE_CACHE) {
            val hit = PARSE_CACHE[processesFile.absolutePath]
            if (hit != null && hit.first == stamp) {
                @Suppress("UNCHECKED_CAST")
                return ArrayList(hit.second as List<ProcessRecord>)
            }
        }
        return try {
            val type = object : TypeToken<MutableList<ProcessRecord>>() {}.type
            val parsed: MutableList<ProcessRecord> =
                gson.fromJson(processesFile.readText(), type) ?: mutableListOf()
            synchronized(PARSE_CACHE) {
                PARSE_CACHE[processesFile.absolutePath] =
                    stamp to ArrayList(parsed)
            }
            ArrayList(parsed)
        } catch (e: Exception) {
            mutableListOf()
        }
    }

    @Synchronized
    fun saveProcesses(list: List<ProcessRecord>) {
        writeAtomic(processesFile, gson.toJson(list))
    }

    @Synchronized
    fun loadJobs(): MutableList<JobFeedEntry> {
        if (!jobsFile.exists()) return mutableListOf()
        return try {
            val type = object : TypeToken<MutableList<JobFeedEntry>>() {}.type
            gson.fromJson(jobsFile.readText(), type) ?: mutableListOf()
        } catch (e: Exception) {
            mutableListOf()
        }
    }

    @Synchronized
    fun addJob(entry: JobFeedEntry) {
        val list = loadJobs()
        list.add(0, entry)
        while (list.size > 100) list.removeAt(list.lastIndex)
        jobsFile.writeText(gson.toJson(list))
    }

    fun logFileFor(processId: String): File {
        requireSafeId(processId)
        return File(dir, "log-$processId.txt").apply { parentFile?.mkdirs() }
    }

    fun deploymentDir(id: String): File {
        requireSafeId(id)
        val root = File(dir, "deployments").apply { mkdirs() }
        return safeJoin(root, id).apply { mkdirs() }
    }

    fun snapshotsDir(): File = File(dir, "snapshots").apply { mkdirs() }

    fun linuxDir(): File = File(dir, "linux").apply { mkdirs() }

    /** The per-agent workspace (remediation P0.2) under this
     * store's root: files/agt/agents/<sanitized agent>/ with home,
     * tmp, downloads and logs subdirectories. */
    fun agentWorkspace(agentId: String): AgentWorkspace.Dirs =
        AgentWorkspace(dir).dirsFor(agentId)
}
