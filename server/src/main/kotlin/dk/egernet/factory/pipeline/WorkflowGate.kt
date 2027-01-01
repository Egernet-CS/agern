package dk.egernet.factory.pipeline

import dk.egernet.factory.db.WorkflowReviewRecord
import dk.egernet.factory.git.WorkflowFile
import dk.egernet.factory.security.HiddenText
import java.security.MessageDigest

/** A push stopped because its workflow files wait for the run's owner; [message] says so. */
internal class WorkflowsUnapproved(message: String) : RuntimeException(message)

/**
 * GitHub runs the workflows of a pushed commit at once, so a person allows changed or outdated ones before the push
 * (docs/ARCHITECTURE.md §6 "Workflow files").
 */
object WorkflowGate {
    /** More than this cannot be read by a person: it is not approved in Agern. */
    const val MAX_DIFF = 300_000
    const val MAX_FILES = 200

    /** The same for the same set of paths with the same modes and contents, whatever else the commit changes. */
    fun key(files: List<WorkflowFile>): String =
        MessageDigest.getInstance("SHA-256").digest(files.sortedBy { it.path }.joinToString("") { "${it.path}\u0000${it.mode}\u0000${it.blob}\u0000" }.toByteArray())
            .joinToString("") { "%02x".format(it) }

    /** [diff] as it is stored; carriage returns and NUL, which would be lost on the way to the page, are written out. */
    fun shown(diff: String): String? = diff.replace("\r", HiddenText.escape("\r")).replace("\u0000", HiddenText.escape("\u0000")).takeIf { it.length <= MAX_DIFF }

    fun blockedText(r: WorkflowReviewRecord): String {
        val changed = r.files.filter { it.change != WorkflowFile.OUTDATED }.map { it.path }
        val outdated = r.files.filter { it.change == WorkflowFile.OUTDATED }.map { it.path }
        return "Not pushed: GitHub runs the workflows of a commit as soon as it is pushed, so the run's owner must allow them first. " +
            listOfNotNull(
                changed.takeIf { it.isNotEmpty() }?.let { "The branch changes ${ProtectedPaths.listed(it)}." },
                outdated.takeIf { it.isNotEmpty() }?.let { "The branch did not change ${ProtectedPaths.listed(it)}, but the version in it is not the current one of `${r.base}`." },
            ).joinToString(" ") +
            if (r.diff == null) " The difference is too large to be shown, so it cannot be allowed in Agern: make it smaller, or bring it into `${r.base}` yourself." else ""
    }

    fun rejectedText(r: WorkflowReviewRecord, by: String): String =
        "@$by did not allow the branch's workflow files: ${ProtectedPaths.listed(r.files.map { it.path })}. Nothing of that was pushed. " +
            "A run that continues from the branch must take these changes back (the files must be as in `${r.base}`)."
}
