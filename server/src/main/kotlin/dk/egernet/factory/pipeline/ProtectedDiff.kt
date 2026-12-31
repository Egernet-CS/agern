package dk.egernet.factory.pipeline

import dk.egernet.factory.AppJson
import dk.egernet.factory.ConfirmationFileDto
import dk.egernet.factory.git.FileDiff
import dk.egernet.factory.git.WorkflowFile
import dk.egernet.factory.security.Tokens
import kotlinx.serialization.builtins.ListSerializer

/**
 * The protected files of a chat's push, one by one, as a person reads them before confirming (docs/ARCHITECTURE.md §7
 * "Confirmations"). The limits are [WorkflowGate]'s, and so is the rule: what cannot be shown cannot be confirmed.
 */
object ProtectedDiff {
    private const val NONE = "000000"
    private const val SUBMODULE = "160000"
    private const val LINK = "120000"

    /** [diffs]: what [paths] differ in from the base branch now; null when it is too much to read. */
    fun files(paths: List<String>, outdated: Set<String>, diffs: (List<String>) -> Map<String, FileDiff>?): List<ConfirmationFileDto> {
        val listed = paths.take(WorkflowGate.MAX_FILES)
        fun change(path: String) = if (path in outdated) WorkflowFile.OUTDATED else WorkflowFile.CHANGED
        val found = if (paths.size > WorkflowGate.MAX_FILES) null else diffs(paths)
        if (found == null) {
            val why = if (paths.size > WorkflowGate.MAX_FILES) "there are more than ${WorkflowGate.MAX_FILES} protected files" else TOO_LARGE
            return listed.map { ConfirmationFileDto(it, change(it), notShown = why) }
        }
        var room = WorkflowGate.MAX_DIFF
        return listed.map { path ->
            val d = found[path] ?: return@map ConfirmationFileDto(path, ConfirmationFileDto.SAME)
            val text = WorkflowGate.shown(d.text)?.takeIf { it.length <= room }
            val why = when {
                // Bytes that are no UTF-8 all read as the same character.
                '\u0000' in d.text || '\uFFFD' in d.text -> "it is binary, or not valid UTF-8 text"
                text == null -> TOO_LARGE
                else -> null
            }
            if (why == null) room -= text!!.length
            ConfirmationFileDto(path, if (d.newMode == NONE) WorkflowFile.DELETED else change(path), notes(d), text.takeIf { why == null }, why)
        }
    }

    private const val TOO_LARGE = "the difference is too large"

    private fun notes(d: FileDiff): List<String> = listOfNotNull(
        if (d.oldMode == d.newMode || d.oldMode == NONE || d.newMode == NONE) null else "It was ${kind(d.oldMode)} and becomes ${kind(d.newMode)}.",
        if (d.oldMode == NONE && d.newMode != "100644") "It is ${kind(d.newMode)}." else null,
        if (d.newMode == LINK) "The difference shows where the link points, not what is there." else null,
        if (SUBMODULE in listOf(d.oldMode, d.newMode)) "Only the commit the submodule points to is shown, not the files in it." else null,
    )

    private fun kind(mode: String) = when (mode) {
        "100644" -> "an ordinary file"
        "100755" -> "an executable file"
        LINK -> "a symbolic link"
        SUBMODULE -> "a submodule"
        else -> "of mode $mode"
    }

    /** The same for exactly the same files and differences. */
    fun key(files: List<ConfirmationFileDto>): String = Tokens.sha256Hex(AppJson.encodeToString(ListSerializer(ConfirmationFileDto.serializer()), files))
}
