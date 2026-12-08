package com.novainc.agt.deploy

import com.novainc.agt.agent.AgentOwnership
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * The outcome of a define, delete or list: the macro as it now
 * stands, the macros a list may show, or the refusal the job
 * answers with. The refusal strings are the job plane's own:
 * a missing macro and another agent's macro both answer
 * "no such macro", exactly as every other record job behaves,
 * so names are never an oracle.
 */
sealed class MacroOutcome {
    data class Done(val macro: Macro) : MacroOutcome()
    data class Listed(val macros: List<Macro>) : MacroOutcome()
    data class Refused(val reason: String) : MacroOutcome()
}

/**
 * The outcome of one macro run. A run that happened reports
 * its real exit code and the tail of its captured output,
 * whatever the code was: a failing command is a run, not a
 * refusal. A command that could not start at all is its own
 * outcome, reported plainly here, in the job result and in
 * the run log. A run that never started because the macro is
 * unknown to this signer, or because the same macro is
 * already running, is a refusal.
 */
sealed class MacroRunOutcome {
    data class Ran(val macro: Macro, val exitCode: Int, val tail: String) :
        MacroRunOutcome()

    data class StartFailed(val macro: Macro, val reason: String) :
        MacroRunOutcome()

    data class Refused(val reason: String) : MacroRunOutcome()
}

/**
 * What one execution of a macro command produced, the shape
 * the native layer's one shot run already answers in
 * (NativeLinux.RunResult). The executor seam is this shape so
 * tests drive runs through a fake and the runtime wires the
 * real native layer, with no change to the service either
 * way.
 */
data class MacroRunResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String
)

/**
 * Macro operations (deploy platform, item 31): define a
 * button, delete it, list the buttons a signer may see, and
 * run one. This is the logic the macro jobs on the signed job
 * plane run; the JobEngine branches are thin adapters over it.
 *
 * The gates, as the job kinds declare them: define and
 * delete sit behind the main agent gate in JobEngine (the
 * addon_install trust level), and this service adds nothing
 * to them. Run and list sit behind the existing ownership
 * gate, applied the way stop and restart apply it: the
 * macro's creator is its owner, a signer may run or see only
 * macros it may access, and a missing macro and a foreign
 * macro answer identically.
 *
 * A run is supervised here, in the small: the service holds
 * the set of macros with a run in flight, refuses a second
 * run of the same macro while one is running, captures the
 * run's output to the macro's own capped run log, and
 * answers with the real exit code and the output's tail.
 * Runs execute on the calling thread, the command job's own
 * shape: the job plane handles one job at a time, and the
 * executor's timeout is the bound on a run's length.
 *
 * Storage, execution, the run log and redaction ride lambdas,
 * the InstanceGroupService pattern, so the gates, the
 * validation and the run semantics are exercised directly in
 * tests; the runtime wires the real store, the real native
 * layer and the vault redactor.
 */
class MacroService(
    private val loadMacros: () -> List<Macro>,
    private val saveMacros: (List<Macro>) -> Unit,
    private val executor: (command: String) -> MacroRunResult,
    private val appendRunLog: (macroId: String, text: String) -> Unit =
        { _, _ -> },
    private val deleteRunLog: (macroId: String) -> Unit = {},
    private val redact: (String) -> String = { it }
) {

    /** The macros with a run in flight right now, by record
     * id. A macro id enters before its run starts and leaves
     * when the run's outcome is settled, in a finally, so a
     * failed run can never wedge the button. */
    private val inFlight: MutableSet<String> =
        ConcurrentHashMap.newKeySet()

    /** True while this macro has a run in flight. */
    fun isRunning(macroId: String): Boolean = macroId in inFlight

    /** The macro a run or list may touch: it exists under this
     * name and the signer may access its creator. Anything
     * else reads as absent, which is what makes the job's
     * answer identical for missing and foreign. */
    private fun accessibleMacro(
        name: String, signerId: String, signerRole: String?
    ): Macro? {
        val m = loadMacros().firstOrNull { it.name == name } ?: return null
        if (!AgentOwnership.canAccess(
                signerId, signerRole, Macros.storedCreatedBy(m)
            )
        ) {
            return null
        }
        return m
    }

    /**
     * Define a macro: a new name mints a record, an existing
     * name is redefined in place (the new icon and command
     * land, the id, creator and creation time stand, the
     * update stamp moves). Names are unique across the host
     * because the job plane addresses macros by name. The
     * record's creator is the verified signer, never a
     * payload field. Validation runs first and refuses whole:
     * a bad definition changes nothing.
     */
    fun define(
        name: String,
        icon: String,
        command: String,
        signerId: String,
        now: Long = System.currentTimeMillis()
    ): MacroOutcome {
        val macroName = name.trim()
        val iconName = icon.trim()
        Macros.validationError(macroName, iconName, command)?.let {
            return MacroOutcome.Refused(it)
        }
        val macros = loadMacros()
        val existing = macros.firstOrNull { it.name == macroName }
        return if (existing == null) {
            val macro = Macro(
                id = UUID.randomUUID().toString(),
                name = macroName,
                icon = iconName,
                command = command,
                createdBy = signerId,
                createdAt = now,
                updatedAt = now
            )
            saveMacros(macros + macro)
            MacroOutcome.Done(macro)
        } else {
            val updated = Macros.redefined(existing, iconName, command, now)
            saveMacros(macros.map { if (it.id == existing.id) updated else it })
            MacroOutcome.Done(updated)
        }
    }

    /**
     * Delete a macro whole: the record goes and its run log
     * goes with it. A macro with a run in flight is not
     * deleted under its own run: the refusal says so, and the
     * record stands until the run settles.
     */
    fun delete(name: String): MacroOutcome {
        val macroName = name.trim()
        val macros = loadMacros()
        val macro = macros.firstOrNull { it.name == macroName }
            ?: return MacroOutcome.Refused("no such macro")
        if (isRunning(macro.id)) {
            return MacroOutcome.Refused("macro is running")
        }
        saveMacros(macros.filter { it.id != macro.id })
        deleteRunLog(macro.id)
        return MacroOutcome.Done(macro)
    }

    /** The macros this signer may see: the ownership gate
     * applied per record, so the main agent sees every macro
     * and an admitted agent sees only its own. */
    fun list(signerId: String, signerRole: String?): MacroOutcome {
        val visible = loadMacros().filter {
            AgentOwnership.canAccess(
                signerId, signerRole, Macros.storedCreatedBy(it)
            )
        }
        return MacroOutcome.Listed(visible)
    }

    /**
     * Run one macro. The gate runs first (missing and foreign
     * answer identically), then the in flight guard: a macro
     * already running refuses the second run with that reason,
     * before anything executes. The run itself goes through
     * the executor seam; its captured output is redacted,
     * written to the macro's run log under a header naming the
     * run and a footer carrying the exit code, and the answer
     * carries the real exit code and the output's tail. An
     * executor that throws is a command that could not start:
     * the failure is written to the run log and answered
     * plainly, never dressed as a run with an invented code.
     */
    fun run(
        name: String,
        signerId: String,
        signerRole: String?,
        now: Long = System.currentTimeMillis()
    ): MacroRunOutcome {
        val macro = accessibleMacro(name.trim(), signerId, signerRole)
            ?: return MacroRunOutcome.Refused("no such macro")
        if (!inFlight.add(macro.id)) {
            return MacroRunOutcome.Refused("macro already running")
        }
        try {
            val command = Macros.storedCommand(macro)
            val result = try {
                executor(command)
            } catch (e: Exception) {
                val reason = "macro command could not start: " +
                    (e.message ?: e.javaClass.simpleName)
                appendRunLog(
                    macro.id,
                    "[agt] macro run at $now by $signerId: $command\n" +
                        "[agt] $reason\n"
                )
                return MacroRunOutcome.StartFailed(macro, reason)
            }
            val output = redact(result.stdout + result.stderr)
            appendRunLog(
                macro.id,
                "[agt] macro run at $now by $signerId: $command\n" +
                    outputCapped(output) +
                    "[agt] exit code ${result.exitCode}\n"
            )
            return MacroRunOutcome.Ran(
                macro, result.exitCode, output.takeLast(TAIL_CHARS)
            )
        } finally {
            inFlight.remove(macro.id)
        }
    }

    /** One run's captured output as it lands in the run log:
     * capped, so a runaway command cannot write an unbounded
     * record (the store rotates the file at the shared cap as
     * well; this cap bounds a single run's entry). */
    private fun outputCapped(output: String): String =
        if (output.length > RUN_LOG_ENTRY_CAP) {
            output.takeLast(RUN_LOG_ENTRY_CAP)
        } else {
            output
        }

    companion object {
        /** The output tail a run's job result carries, the
         * command job's own result cap. */
        const val TAIL_CHARS = 4000

        /** The most one run may write into the run log. */
        const val RUN_LOG_ENTRY_CAP = 200_000
    }
}
