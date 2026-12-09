package com.novainc.agt.dashboard

import com.novainc.agt.core.Deployment
import com.novainc.agt.deploy.DeploymentEngine
import com.novainc.agt.features.ExitRecord

/** The host row of the dashboard home page: exactly the
 * values the spec hostTelemetry source carries (device,
 * deployments running and total, jobs recorded, addons
 * installed, spec version), read from the same stores. The
 * device figures (battery, memory, uptime and the rest)
 * ride the separate DeviceMetrics reading, whose sources
 * are the phone's own Android metric APIs. */
data class HostStatus(
    val deviceId: String,
    val deploymentsRunning: Int,
    val deploymentsTotal: Int,
    val jobsTotal: Int,
    val addonsTotal: Int,
    val specVersion: Long
)

/** One row of the deployments page: the record's own fields
 * plus the supervisor's live display status. */
data class DashboardDeployment(
    val id: String,
    val name: String,
    val status: String,
    val port: Int,
    val slug: String,
    val activeProfile: String,
    val lastTriggerSource: String?,
    val lastTriggerAt: Long?,
    val createdAt: Long
)

/** One deployment's recent log lines, newest content last,
 * exactly as the supervisor's log holds them (already
 * redacted on write and again on read by the supervisor). */
data class DeploymentLogBlock(
    val deploymentId: String,
    val name: String,
    val lines: List<String>
)

/** One line of the timeline page: an exit, or a deployment
 * event (created, redeployed by a trigger, profile switch),
 * newest first when the page renders. */
data class TimelineEvent(
    val at: Long,
    val title: String,
    val detail: String
)

/**
 * The dashboard's read seam over the app's own state: the
 * same stores the spec data sources read (deployments,
 * deployment logs, jobs, addons, exit records, host
 * telemetry, the feature action log), narrowed to what the
 * pages show. The server depends only on this interface, so
 * its tests run against a fake with fixed values and every
 * assertion about a rendered page is an assertion about real
 * store content, never about a mock of the server itself.
 */
interface DashboardData {
    fun hostStatus(): HostStatus
    fun deployments(): List<DashboardDeployment>
    fun deploymentLogs(): List<DeploymentLogBlock>
    fun actionLog(): List<String>
    fun timeline(): List<TimelineEvent>

    /** The device metrics reading behind the Overview and
     * Resources pages (dashboard redesign, 2026-12-08). A
     * default, so a data source with no metrics reader
     * wired answers the empty reading and those pages
     * render their store cards only; the production
     * implementation overrides it with the real reader. */
    fun deviceMetrics(): DeviceMetrics = DeviceMetrics.EMPTY
}

/**
 * The production [DashboardData]: plain reads of the app's
 * stores, wired by AgtRuntime from the same components the
 * telemetry and the spec data layer read. Every seam is a
 * lambda so this class stays free of Android types and the
 * wiring stays visible in the runtime.
 */
class RuntimeDashboardData(
    private val loadDeployments: () -> List<Deployment>,
    private val displayStatus: (Deployment) -> String,
    private val readDeploymentLog: (deploymentId: String) -> String,
    private val jobsTotal: () -> Int,
    private val addonsTotal: () -> Int,
    private val specVersion: () -> Long,
    private val deviceId: () -> String,
    private val exitRecords: () -> List<ExitRecord>,
    private val actionLogLines: () -> List<String>,
    private val metricsReader: () -> DeviceMetrics = { DeviceMetrics.EMPTY }
) : DashboardData {

    /** The metrics reader's answer, guarded the way every
     * other read here is: a reader that throws answers the
     * empty reading, and the pages degrade to the store
     * cards rather than failing. */
    override fun deviceMetrics(): DeviceMetrics =
        try {
            metricsReader()
        } catch (e: Exception) {
            DeviceMetrics.EMPTY
        }

    override fun hostStatus(): HostStatus {
        val live = loadDeployments().filter { it.deletedAt == null }
        return HostStatus(
            deviceId = deviceId(),
            deploymentsRunning = live.count { displayStatus(it) == "running" },
            deploymentsTotal = live.size,
            jobsTotal = jobsTotal(),
            addonsTotal = addonsTotal(),
            specVersion = specVersion()
        )
    }

    override fun deployments(): List<DashboardDeployment> =
        loadDeployments()
            .filter { it.deletedAt == null }
            .map { d ->
                DashboardDeployment(
                    id = d.id,
                    name = d.name,
                    status = displayStatus(d),
                    port = d.port,
                    slug = DeploymentEngine.storedSlug(d),
                    activeProfile = d.activeProfile?.takeIf { it.isNotBlank() } ?: "",
                    lastTriggerSource = d.lastTriggerSource,
                    lastTriggerAt = d.lastTriggerAt,
                    createdAt = d.createdAt
                )
            }

    override fun deploymentLogs(): List<DeploymentLogBlock> =
        loadDeployments()
            .filter { it.deletedAt == null }
            .mapNotNull { d ->
                val text = try {
                    readDeploymentLog(d.id)
                } catch (e: Exception) {
                    ""
                }
                if (text.isBlank()) {
                    null
                } else {
                    DeploymentLogBlock(
                        deploymentId = d.id,
                        name = d.name,
                        lines = text.lines()
                            .dropLastWhile { it.isEmpty() }
                            .takeLast(LOG_LINES_PER_DEPLOYMENT)
                    )
                }
            }

    override fun actionLog(): List<String> =
        try {
            actionLogLines().takeLast(ACTION_LOG_LINES).asReversed()
        } catch (e: Exception) {
            emptyList()
        }

    override fun timeline(): List<TimelineEvent> {
        val events = mutableListOf<TimelineEvent>()
        for (r in exitRecords()) {
            val detail = listOfNotNull(
                r.processName?.takeIf { it.isNotBlank() },
                r.description?.takeIf { it.isNotBlank() }
            ).joinToString(" · ")
            events += TimelineEvent(
                at = r.timestampMs,
                title = "App exit: ${r.reasonName}",
                detail = detail
            )
        }
        for (d in loadDeployments()) {
            events += TimelineEvent(
                at = d.createdAt,
                title = "Deployment created",
                detail = d.name
            )
            val triggerAt = d.lastTriggerAt
            if (triggerAt != null && triggerAt > 0) {
                events += TimelineEvent(
                    at = triggerAt,
                    title = "Redeployed by ${d.lastTriggerSource ?: "trigger"}",
                    detail = d.name
                )
            }
            val switchedAt = d.profileSwitchedAt
            if (switchedAt != null && switchedAt > 0) {
                val profile = d.activeProfile?.takeIf { it.isNotBlank() }
                val by = d.profileSwitchedBy?.takeIf { it.isNotBlank() }
                events += TimelineEvent(
                    at = switchedAt,
                    title = "Profile switched" + (profile?.let { " to $it" } ?: ""),
                    detail = d.name + (by?.let { " · by $it" } ?: "")
                )
            }
        }
        return events.sortedByDescending { it.at }.take(TIMELINE_EVENTS)
    }

    companion object {
        const val LOG_LINES_PER_DEPLOYMENT = 120
        const val ACTION_LOG_LINES = 100
        const val TIMELINE_EVENTS = 100
    }
}
