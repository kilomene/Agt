package com.novainc.agt.dashboard

/** Plain view records for the PC section. The PC service
 * shapes the paired node answers into these values, so the
 * pages render real readings or honest empty words and
 * never invent computer data. */

data class PcFileView(
    val name: String,
    val path: String,
    val directory: Boolean,
    val sizeBytes: Long,
    val modifiedMs: Long
)

data class PcProgramView(
    val pid: String,
    val name: String,
    val detail: String
)

data class PcUsbView(
    val name: String,
    val detail: String
)

data class PcApprovalView(
    val id: String,
    val action: String,
    val target: String,
    val consequence: String,
    val expiresAt: String
)

data class PcRootStepView(
    val title: String,
    val detail: String,
    val state: String
)

data class PcComputerView(
    val id: String,
    val name: String,
    val detail: String,
    val state: String,
    val selected: Boolean,
    val macAddress: String,
    val lastWord: String
)

data class PcAuditView(
    val action: String,
    val detail: String,
    val outcome: String
)

data class PcPowerApprovalView(
    val computer: String,
    val action: String,
    val title: String,
    val consequence: String,
    val approvalId: String,
    val macAddress: String,
    val wakeName: String
)

data class PcPageView(
    val section: String,
    val paired: Boolean,
    val nodeName: String,
    val address: String,
    val linkRoad: String,
    val nodeState: String,
    val approvalCount: Int,
    val cpuPercent: Double?,
    val memoryFreeBytes: Long?,
    val memoryTotalBytes: Long?,
    val driveFreeBytes: Long?,
    val driveTotalBytes: Long?,
    val pendingState: String,
    val pendingNodeName: String,
    val error: String,
    val filesPath: String,
    val files: List<PcFileView>,
    val fileReadPath: String,
    val fileContent: String,
    val searchQuery: String,
    val searchHits: List<PcFileView>,
    val terminalCommand: String,
    val terminalOutput: String,
    val programs: List<PcProgramView>,
    val screenImage: String,
    val screenNote: String,
    val usbDevices: List<PcUsbView>,
    val toolsText: String,
    val approvals: List<PcApprovalView>,
    val rootSteps: List<PcRootStepView>,
    val rootNote: String,
    val computers: List<PcComputerView> = emptyList(),
    val chosenName: String = "",
    val chosenOs: String = "",
    val chosenVersion: String = "",
    val autostartWords: String = "",
    val updateWords: String = "",
    val auditRecords: List<PcAuditView> = emptyList(),
    val chainSound: Boolean = true,
    val chainWords: String = "",
    val powerApproval: PcPowerApprovalView? = null,
    val revokeName: String = "",
    val screenWidth: Int = 0,
    val screenHeight: Int = 0
) {
    companion object {
        fun unpaired(section: String, pendingState: String = "",
            pendingNodeName: String = "", address: String = ""
        ): PcPageView = PcPageView(
            section = section,
            paired = false,
            nodeName = "",
            address = address,
            linkRoad = "none",
            nodeState = "",
            approvalCount = 0,
            cpuPercent = null,
            memoryFreeBytes = null,
            memoryTotalBytes = null,
            driveFreeBytes = null,
            driveTotalBytes = null,
            pendingState = pendingState,
            pendingNodeName = pendingNodeName,
            error = "",
            filesPath = "",
            files = emptyList(),
            fileReadPath = "",
            fileContent = "",
            searchQuery = "",
            searchHits = emptyList(),
            terminalCommand = "",
            terminalOutput = "",
            programs = emptyList(),
            screenImage = "",
            screenNote = "",
            usbDevices = emptyList(),
            toolsText = "",
            approvals = emptyList(),
            rootSteps = emptyList(),
            rootNote = ""
        )
    }
}
