package dk.egernet.factory.runner

import java.util.Base64

/**
 * What runs in the containers that work with the server's own repositories (docs/ARCHITECTURE.md §9 "Repositories of the
 * server"). Only packs come from an agent's tree, never configuration; the settings are still written again before every
 * command, and nothing git would take from elsewhere (system and user configuration, hooks, attributes, replaced objects,
 * other object stores) is read. Exit 46: too large, 47: not what was announced.
 */
internal object BrokerScripts {
    /** The git commands the server uses in its repositories. */
    val COMMANDS = setOf(
        "fetch", "push", "ls-remote", "rev-parse", "rev-list", "for-each-ref", "cat-file", "update-ref", "symbolic-ref", "diff",
        "ls-tree", "config", "merge-base", "log",
    )

    private const val CONFIG = "[core]\n\trepositoryformatversion = 0\n\tbare = true\n\thooksPath = /dev/null\n\tfsmonitor = false\n\tattributesFile = /dev/null\n" +
        "[credential]\n\thelper =\n[http]\n\tfollowRedirects = false\n\tproxy =\n[gc]\n\tautoDetach = false\n[maintenance]\n\tautoDetach = false\n" +
        "[submodule]\n\trecurse = false\n[fetch]\n\trecurseSubmodules = false\n[push]\n\trecurseSubmodules = no\n\tfollowTags = false\n"

    private const val PREPARE = "set -e; umask 077; export GIT_DIR=. GIT_CONFIG_NOSYSTEM=1 GIT_CONFIG_GLOBAL=/dev/null GIT_ATTR_NOSYSTEM=1 " +
        "GIT_NO_REPLACE_OBJECTS=1 GIT_GRAFT_FILE=/nonexistent/grafts GIT_TERMINAL_PROMPT=0 GIT_ASKPASS=/bin/false HOME=/nonexistent; " +
        "[ -d objects ] || git init -q --bare --template= -b main .; " +
        "rm -rf hooks info/attributes info/grafts commondir config.worktree worktrees modules shallow refs/replace " +
        "objects/info/alternates objects/info/http-alternates agern-in.bundle; " +
        "printf '%s' '" + CONFIG + "' >config; "

    const val GIT = PREPARE + "exec git \"\$@\""
    const val REFS = "git for-each-ref --format='%(objectname) %(refname)'"
    const val BROKER_REFS = PREPARE + REFS

    /**
     * [BROKER_REFS] before \$1 is taken. A commit below one of the refs is here with its history, so it only gets its ref: a
     * bundle would be empty, which git refuses. (A commit that no ref reaches may lack its history and is taken.)
     */
    const val TAKE_REFS = PREPARE + "if [ -n \"\$(git for-each-ref --count=1 --contains \"\$1\" 2>/dev/null)\" ]; then git update-ref \"refs/agern/in/\$1\" \"\$1\"; fi; " + REFS

    /** \$1: the commit, \$2: the size limit; the bundle on stdin. */
    const val TAKE = PREPARE + "head -c \$((\$2 + 1)) >agern-in.bundle; trap 'rm -f agern-in.bundle' EXIT; " +
        "[ \$(wc -c <agern-in.bundle) -le \"\$2\" ] || exit 46; " +
        "h=\$(git bundle list-heads agern-in.bundle) || exit 47; [ \"\$h\" = \"\$1 HEAD\" ] || exit 47; " +
        "GIT_ALLOW_PROTOCOL=file git -c transfer.fsckObjects=true -c fetch.fsckObjects=true fetch -q --no-tags --no-write-fetch-head ./agern-in.bundle \"+HEAD:refs/agern/in/\$1\"; " +
        "[ \"\$(git rev-parse --verify \"refs/agern/in/\$1^{commit}\")\" = \"\$1\" ] || { git update-ref -d \"refs/agern/in/\$1\"; exit 47; }"

    /** Revisions on stdin; writes nothing when the other side has everything. */
    const val GIVE = PREPARE + "r=\$(mktemp); trap 'rm -f \"\$r\"' EXIT; cat >\"\$r\"; [ -n \"\$(git rev-list -n 1 --ignore-missing --stdin <\"\$r\")\" ] || exit 0; " +
        "git bundle create -q - --ignore-missing --stdin <\"\$r\""

    /** In a tree: \$1 is the directory in it, \$2 `git` when that is a git directory itself. */
    private const val TREE = "set -e; export GIT_CONFIG_NOSYSTEM=1 GIT_NO_REPLACE_OBJECTS=1 GIT_GRAFT_FILE=/nonexistent/grafts GIT_TERMINAL_PROMPT=0; " +
        "g() { git -c core.fsmonitor=false -c core.hooksPath=/dev/null \"\$@\"; }; mkdir -p -- \"./\$1\"; cd -- \"./\$1\"; [ \"\$2\" != git ] || export GIT_DIR=.; "
    const val TREE_REFS = TREE + "if [ \"\$2\" = git ]; then [ -d objects ] || { g init -q --bare --template= .; g config core.bare false; }; " +
        "else [ -e .git ] || g init -q -b agern-empty .; fi; g for-each-ref --format='%(objectname) %(refname)'"
    const val TREE_BUNDLE = TREE + "d=\$(g rev-parse --git-dir); t=\$(mktemp \"\$d/agern-in.XXXXXX\"); trap 'rm -f \"\$t\"' EXIT; cat >\"\$t\"; [ -s \"\$t\" ] || exit 0; g bundle unbundle \"\$t\" >/dev/null"
    const val TREE_UPDATE = TREE + "g update-ref --no-deref --stdin"

    /** `Authorization` for git's access to GitHub with [token]. */
    fun basic(token: String): String = Base64.getEncoder().encodeToString("x-access-token:$token".toByteArray())

    /** The credential goes to the address of this one repository; redirects are not followed and no other protocol is allowed. */
    fun env(remote: Remote?): Map<String, String> {
        if (remote == null) return mapOf("GIT_ALLOW_PROTOCOL" to "none")
        val url = Names.url(remote.url)
        val e = linkedMapOf("GIT_ALLOW_PROTOCOL" to url.substringBefore("://"))
        remote.token?.let {
            if (!TOKEN.matches(it)) throw ProtocolException("invalid token")
            e += mapOf("GIT_CONFIG_COUNT" to "1", "GIT_CONFIG_KEY_0" to "http.$url.extraheader", "GIT_CONFIG_VALUE_0" to "AUTHORIZATION: basic ${basic(it)}")
        }
        return e
    }

    private val TOKEN = Regex("^[!-~]{1,1000}$")
    private val CREDENTIAL_KEYS = setOf("GH_TOKEN", "GITHUB_TOKEN", "GH_ENTERPRISE_TOKEN", "GITHUB_ENTERPRISE_TOKEN")

    /** A container that an agent controls, or that sees what an agent can write, never gets a credential for GitHub. */
    fun withoutCredential(env: Map<String, String>): Map<String, String> {
        if (env.any { (k, v) -> k in CREDENTIAL_KEYS || k.startsWith("GIT_CONFIG_") && v.contains("extraheader", true) || v.contains("authorization:", true) })
            throw ProtocolException("a credential for GitHub is not allowed here")
        return env
    }
}
