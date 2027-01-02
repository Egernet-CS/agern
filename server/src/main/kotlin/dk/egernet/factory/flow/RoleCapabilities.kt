package dk.egernet.factory.flow

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Which sandbox tools a role gets (docs/ARCHITECTURE.md §5 "Sandboxes"). */
@Serializable
enum class RoleSandbox {
    @SerialName("none") NONE,

    /** Only what the sandbox offers, to plan with. */
    @SerialName("plan") PLAN,

    /** The read-only review sandbox. */
    @SerialName("review") REVIEW,

    /** The run's read-write sandbox. */
    @SerialName("build") BUILD,
}

/** What a role's agent may use besides its work tree. */
@Serializable
data class RoleCapabilities(
    val sandbox: RoleSandbox = RoleSandbox.NONE,
    /** May attach screenshots to its stage. */
    val screenshots: Boolean = false,
    /** May have images generated. */
    val images: Boolean = false,
    /** Accepts messages from the run's owner while it works. */
    val messages: Boolean = false,
)
