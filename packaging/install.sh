#!/usr/bin/env bash
# Install or update Agern (the software factory) on this host.
#
# From a fresh host (downloads the latest release, verifies its signature, installs):
#   sudo bash install.sh --signers /root/agern-release-signers [--version 1.2.3]
# The signers file holds the public release key(s). Get it, and check its fingerprint, as described in
# docs/INSTALL-LINUX.md, "Release signatures": this script never trusts a key that came with a download.
# On a host that already has a signed Agern the installed keys are used and --signers is not needed.
#
# From an unpacked release tarball that you verified or built yourself:
#   sudo ./install.sh --allow-unsigned
#
# --force allows installing an older version than the installed one, after a confirmation on the
# terminal. (--release-dir DIR and --version-checked are how 'agern upgrade' hands over a release.)
#
# What it does (as root):
#   - creates the unprivileged service user 'agern' (never root) if it does not exist
#   - unpacks the release to /opt/agern/versions/<version> and points /opt/agern/current at it
#     (the version that was current becomes /opt/agern/previous, for 'agern rollback')
#   - creates /etc/agern/agern.env on first install, with a freshly generated FACTORY_MASTER_KEY
#     (mode 0600; never overwritten afterwards, the key is never printed)
#   - creates the data directory (/var/lib/agern on Linux, /usr/local/var/agern on macOS)
#   - registers a systemd service (Linux) or a launchd daemon (macOS)
#   - on an update: restarts and checks /api/health, switching back automatically on failure
#
# Environment overrides:
#   AGERN_PREFIX       install prefix (default /opt/agern). Without root it is required, and the
#                      install is self-contained under it: config in <prefix>/etc, data in
#                      <prefix>/data, logs in <prefix>/log, no service manager (pid file).
#   AGERN_CONF_DIR, AGERN_DATA_DIR, AGERN_LOG_DIR, AGERN_USER, AGERN_SERVICE (systemd|launchd|none),
#   AGERN_SERVICE_PATH (PATH for the service), AGERN_RELEASE_BASE_URL (download location).

# shellcheck disable=SC2015 # 'test && a || b' where a cannot fail
set -euo pipefail

DEFAULT_BASE="https://github.com/Egernet-CS/agern/releases"
LAUNCHD_LABEL="dk.egernet.agern"
SEMVER_RE='^[0-9]+\.[0-9]+\.[0-9]+(-[0-9A-Za-z.-]+)?(\+[0-9A-Za-z.-]+)?$'

info() { printf 'install: %s\n' "$*"; }
warn() { printf 'install: warning: %s\n' "$*" >&2; }
die()  { printf 'install: error: %s\n' "$*" >&2; exit 1; }

# >>> release verification >>>
# The same block is in packaging/agern and packaging/install.sh, and scripts/sign-release.sh reads it
# from packaging/agern; scripts/signed-release-test.sh fails when the copies differ.
#
# A release carries MANIFEST (what was released: version, channel, date, commit, and the SHA-256 and
# size of every file) and MANIFEST.sig, an 'ssh-keygen -Y sign' signature made offline by a release
# key. The public keys that count are in release-signers of the *installed* version, root-owned, never
# in anything downloaded. These functions print a reason and return 1; every caller stops on that.
RELEASE_SIGNER_ID=agern-release
RELEASE_NAMESPACE=agern-release-manifest
RELEASE_MANIFEST_MAX=65536
RELEASE_SEMVER_RE='^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)(-[0-9A-Za-z-]+(\.[0-9A-Za-z-]+)*)?$'
RELEASE_SIGNER_RE='^agern-release namespaces="agern-release-manifest" (ssh-ed25519|sk-ssh-ed25519@openssh\.com|sk-ecdsa-sha2-nistp256@openssh\.com) [A-Za-z0-9+/]+=*( .*)?$'

sha256_of() {
    if command -v sha256sum >/dev/null 2>&1; then
        sha256sum <"$1" | awk '{print $1}'
    elif command -v shasum >/dev/null 2>&1; then
        shasum -a 256 <"$1" | awk '{print $1}'
    else
        openssl dgst -sha256 <"$1" | awk '{print $NF}'
    fi
}

# trusted_path PATH — PATH is no symlink, is not writable by group or others, and belongs to root
# (or, in an unprivileged run, to the caller).
trusted_path() {
    local o m
    [ -e "$1" ] && [ ! -L "$1" ] || return 1
    o=$(stat -c %u "$1" 2>/dev/null || stat -f %u "$1") || return 1
    m=$(stat -c %a "$1" 2>/dev/null || stat -f %Lp "$1") || return 1
    [ "$o" = 0 ] || [ "$o" = "$(id -u)" ] || return 1
    case $m in *[2367]? | *[2367]) return 1 ;; esac
    return 0
}

# signers_ready FILE — FILE is a trusted allowed_signers file with at least one release key, and
# nothing in it but comments and lines of the one accepted form.
signers_ready() {
    local f=$1 line n=0
    if [ ! -f "$f" ]; then
        warn "no trusted release keys: $f does not exist, so no release can be verified (docs/INSTALL-LINUX.md, \"Release signatures\")"
        return 1
    fi
    if ! trusted_path "$f" || ! trusted_path "$(dirname "$f")"; then
        warn "$f is not trusted: it and its directory must belong to root, not be symbolic links and not be writable by group or others"
        return 1
    fi
    while IFS= read -r line || [ -n "$line" ]; do
        case $line in '' | '#'*) continue ;; esac
        if ! [[ $line =~ $RELEASE_SIGNER_RE ]]; then
            warn "$f has a line that is not a release key; not using the file"
            return 1
        fi
        n=$((n + 1))
    done <"$f"
    if [ "$n" -eq 0 ]; then
        warn "no trusted release key is configured in $f, so no release can be verified (docs/INSTALL-LINUX.md, \"Release signatures\")"
        return 1
    fi
    return 0
}

release_channel_of() { case $1 in *-*) echo prerelease ;; *) echo stable ;; esac; }

# verify_manifest MANIFEST SIGNATURE SIGNERS — checks the signature first and reads the manifest only
# after that. Sets M_VERSION, M_CHANNEL (stable | prerelease), M_DATE, M_COMMIT, M_CONTROL (what the signer
# says about the control build, scripts/control-build.sh) and M_FILES (lines '<sha256> <size> <name>').
verify_manifest() {
    local m=$1 s=$2 signers=$3 f line v out format="" product=""
    local file_re='^([0-9a-f]{64}) ([1-9][0-9]{0,11}) ([A-Za-z0-9][A-Za-z0-9._+~-]*)$'
    local control_re='^(identical|skipped \([A-Za-z0-9 .,:;/_#-]{1,200}\))$'
    M_VERSION="" M_CHANNEL="" M_DATE="" M_COMMIT="" M_CONTROL="" M_FILES=""
    signers_ready "$signers" || return 1
    command -v ssh-keygen >/dev/null 2>&1 || { warn "ssh-keygen not found: install openssh-client to verify releases"; return 1; }
    for f in "$m" "$s"; do
        if [ ! -f "$f" ] || [ -L "$f" ]; then warn "the release has no signed manifest ($(basename "$f") is missing)"; return 1; fi
        if [ "$(($(wc -c <"$f")))" -gt "$RELEASE_MANIFEST_MAX" ]; then warn "$(basename "$f") is too large"; return 1; fi
    done
    if ! out=$(ssh-keygen -Y verify -f "$signers" -I "$RELEASE_SIGNER_ID" -n "$RELEASE_NAMESPACE" -s "$s" <"$m" 2>&1); then
        warn "the release manifest is not signed by a trusted release key (${out:-no reason given})"
        return 1
    fi
    while IFS= read -r line || [ -n "$line" ]; do
        v=${line#*=}
        case $line in
            format=*) [ -z "$format" ] && [ "$v" = 1 ] && format=1 || { warn "unknown manifest format '$v'"; return 1; } ;;
            product=*) [ -z "$product" ] && [ "$v" = agern ] && product=$v || { warn "the manifest is not for agern"; return 1; } ;;
            version=*) [ -z "$M_VERSION" ] && [[ $v =~ $RELEASE_SEMVER_RE ]] && M_VERSION=$v || { warn "bad version in the manifest"; return 1; } ;;
            channel=*) [ -z "$M_CHANNEL" ] && [[ $v =~ ^(stable|prerelease)$ ]] && M_CHANNEL=$v || { warn "bad channel in the manifest"; return 1; } ;;
            date=*) [ -z "$M_DATE" ] && [[ $v =~ ^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}Z$ ]] && M_DATE=$v || { warn "bad date in the manifest"; return 1; } ;;
            commit=*) [ -z "$M_COMMIT" ] && [[ $v =~ ^[0-9a-f]{40}$ ]] && M_COMMIT=$v || { warn "bad commit in the manifest"; return 1; } ;;
            control-build=*) [ -z "$M_CONTROL" ] && [[ $v =~ $control_re ]] && M_CONTROL=$v || { warn "bad control-build in the manifest"; return 1; } ;;
            file=*)
                [[ $v =~ $file_re ]] || { warn "bad file line in the manifest"; return 1; }
                case "$M_FILES" in *" ${v##* }"$'\n'*) warn "the manifest lists ${v##* } twice"; return 1 ;; esac
                M_FILES="$M_FILES$v"$'\n'
                ;;
            *) warn "unknown line in the manifest"; return 1 ;;
        esac
    done <"$m"
    if [ -z "$format" ] || [ -z "$product" ] || [ -z "$M_VERSION" ] || [ -z "$M_CHANNEL" ] || [ -z "$M_DATE" ] ||
        [ -z "$M_COMMIT" ] || [ -z "$M_FILES" ]; then
        warn "the manifest is incomplete"
        return 1
    fi
    if [ "$M_CHANNEL" != "$(release_channel_of "$M_VERSION")" ]; then
        warn "the manifest's channel $M_CHANNEL does not fit version $M_VERSION"
        return 1
    fi
    case $M_CONTROL in skipped*) warn "release $M_VERSION was signed without a control build of agern.jar: ${M_CONTROL#skipped }" ;; esac
    return 0
}

# manifest_file NAME — sets M_SHA and M_SIZE of NAME in the verified manifest.
manifest_file() {
    local sha size name
    M_SHA="" M_SIZE=""
    while read -r sha size name; do
        if [ "$name" = "$1" ]; then M_SHA=$sha M_SIZE=$size; fi
    done <<<"$M_FILES"
    [ -n "$M_SHA" ] || { warn "the signed manifest does not list $1"; return 1; }
}

# verify_file FILE NAME — FILE has exactly the size and SHA-256 the verified manifest gives for NAME.
verify_file() {
    local f=$1 name=$2 size sha
    manifest_file "$name" || return 1
    if [ ! -f "$f" ] || [ -L "$f" ]; then warn "$f is missing"; return 1; fi
    size=$(($(wc -c <"$f")))
    sha=$(sha256_of "$f") || return 1
    if [ "$size" != "$M_SIZE" ] || [ "$sha" != "$M_SHA" ]; then
        warn "$name does not match the signed manifest (expected $M_SHA, $M_SIZE bytes; got $sha, $size bytes)"
        return 1
    fi
    return 0
}

# check_release WANT — the verified manifest is what was asked for: version WANT, or with an empty
# WANT any release of the stable channel.
check_release() {
    if [ -n "$1" ]; then
        [ "$M_VERSION" = "$1" ] || { warn "asked for version $1, but the signed manifest is for $M_VERSION"; return 1; }
    else
        [ "$M_CHANNEL" = stable ] || { warn "asked for the latest stable release, but the signed manifest is for the $M_CHANNEL $M_VERSION"; return 1; }
    fi
    return 0
}
# semver_cmp A B — prints lt, eq or gt (semantic version precedence; build metadata is ignored).
semver_cmp() {
    local LC_ALL=C a=${1%%+*} b=${2%%+*} ca cb pa="" pb="" x y
    ca=${a%%-*} cb=${b%%-*}
    [ "$ca" = "$a" ] || pa=${a#*-}
    [ "$cb" = "$b" ] || pb=${b#*-}
    while [ -n "$ca$cb" ]; do
        x=${ca%%.*} y=${cb%%.*}
        case $ca in *.*) ca=${ca#*.} ;; *) ca="" ;; esac
        case $cb in *.*) cb=${cb#*.} ;; *) cb="" ;; esac
        x=$(semver_id_cmp "${x:-0}" "${y:-0}")
        [ "$x" = eq ] || { echo "$x"; return 0; }
    done
    if [ "$pa" = "$pb" ]; then echo eq; return 0; fi
    [ -n "$pa" ] || { echo gt; return 0; }
    [ -n "$pb" ] || { echo lt; return 0; }
    while :; do
        if [ -z "$pa" ]; then [ -z "$pb" ] && echo eq || echo lt; return 0; fi
        if [ -z "$pb" ]; then echo gt; return 0; fi
        x=${pa%%.*} y=${pb%%.*}
        case $pa in *.*) pa=${pa#*.} ;; *) pa="" ;; esac
        case $pb in *.*) pb=${pb#*.} ;; *) pb="" ;; esac
        x=$(semver_id_cmp "$x" "$y")
        [ "$x" = eq ] || { echo "$x"; return 0; }
    done
}
semver_id_cmp() { # one dot-separated identifier: numbers by value, before words; words by ASCII
    local LC_ALL=C a=$1 b=$2 na=1 nb=1
    case $a in '' | *[!0-9]*) na=0 ;; esac
    case $b in '' | *[!0-9]*) nb=0 ;; esac
    if [ "$na$nb" = 11 ]; then
        a=${a#"${a%%[!0]*}"} b=${b#"${b%%[!0]*}"}
        if [ ${#a} -ne ${#b} ]; then [ ${#a} -lt ${#b} ] && echo lt || echo gt; return 0; fi
    elif [ "$na$nb" = 10 ]; then echo lt; return 0
    elif [ "$na$nb" = 01 ]; then echo gt; return 0; fi
    if [ "$a" = "$b" ]; then echo eq; elif [[ $a < $b ]]; then echo lt; else echo gt; fi
}

# build_date FILE — the date= line of an installed BUILD file, or nothing (older packages have none).
build_date() {
    [ -r "$1" ] || return 0
    sed -n 's/^date=\([0-9]\{4\}-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9]Z\)$/\1/p' "$1" | head -n 1
}

# allow_version VERSION DATE INSTALLED INSTALLED_DATE FORCE — refuses a version, or a build date (when
# both are known), older than the installed one: an old signed release stays validly signed, so this is
# what stops it from being replayed. With FORCE=1 a person can confirm it on a terminal.
allow_version() {
    local v=$1 d=$2 inst=$3 idate=$4 force=$5 why="" answer=""
    [ -n "$inst" ] || return 0
    if [ "$(semver_cmp "$v" "$inst")" = lt ]; then
        why="version $v is older than the installed $inst"
    elif [ -n "$d" ] && [ -n "$idate" ] && [ "${d//[!0-9]/}" -lt "${idate//[!0-9]/}" ]; then
        why="version $v was built $d, which is older than the installed build ($inst, $idate)"
    fi
    [ -n "$why" ] || return 0
    if [ "$force" != 1 ]; then warn "$why (use --force to downgrade)"; return 1; fi
    if [ ! -t 0 ]; then warn "$why; a downgrade must be confirmed on a terminal"; return 1; fi
    warn "$why. Security fixes may be lost and database changes are not undone."
    printf 'Type the version (%s) to downgrade: ' "$v" >&2
    IFS= read -r answer || answer=""
    [ "$answer" = "$v" ] || { warn "not confirmed; nothing was changed"; return 1; }
    return 0
}
# <<< release verification <<<

UPGRADE=0
SIGNERS=""
RELEASE_DIR=""
ALLOW_UNSIGNED=0
FORCE=0
VERSION_CHECKED=0
WANT_VERSION=${AGERN_VERSION:-}
while [ $# -gt 0 ]; do
    case $1 in
        --upgrade) UPGRADE=1 ;;
        --version) shift; WANT_VERSION=${1:?--version needs a value} ;;
        --version=*) WANT_VERSION=${1#--version=} ;;
        --signers) shift; SIGNERS=${1:?--signers needs a file} ;;
        --signers=*) SIGNERS=${1#--signers=} ;;
        --release-dir) shift; RELEASE_DIR=${1:?--release-dir needs a directory} ;;
        --allow-unsigned) ALLOW_UNSIGNED=1 ;;
        --force) FORCE=1 ;;
        --version-checked) VERSION_CHECKED=1 ;;
        -h | --help) sed -n '2,/^$/p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
        *) die "unknown argument: $1" ;;
    esac
    shift
done
WANT_VERSION=${WANT_VERSION#v}

SRC_DIR=$(cd -P "$(dirname "$0")" && pwd -P)
OS=$(uname -s)
IS_ROOT=0
[ "$(id -u)" -eq 0 ] && IS_ROOT=1
if [ "$IS_ROOT" = 0 ] && [ -z "${AGERN_PREFIX:-}" ]; then
    die "run as root (sudo), or set AGERN_PREFIX for a self-contained unprivileged install"
fi

PREFIX=${AGERN_PREFIX:-/opt/agern}
case $PREFIX in /*) ;; *) PREFIX="$(pwd -P)/$PREFIX" ;; esac
PREFIX=${PREFIX%/}

# The trusted release keys: a file the administrator names, else those of the installed version. The
# ones next to this script are never used: they came with the download.
if [ -z "$SIGNERS" ]; then
    installed_dir=$(cd -P "$PREFIX/current" 2>/dev/null && pwd -P || true)
    [ -n "$installed_dir" ] && SIGNERS="$installed_dir/release-signers"
fi
need_signers() {
    [ -n "$SIGNERS" ] && signers_ready "$SIGNERS" || die "no trusted release key, so the release cannot be verified; nothing was changed. Name the file with the public release key(s): --signers FILE (docs/INSTALL-LINUX.md, \"Release signatures\")"
}

# not_older VERSION DATE — see allow_version.
not_older() {
    [ "$VERSION_CHECKED" = 1 ] && return 0
    local inst=""
    [ -r "$PREFIX/current/VERSION" ] && inst=$(tr -d '[:space:]' <"$PREFIX/current/VERSION")
    allow_version "$1" "$2" "$inst" "$(build_date "$PREFIX/current/BUILD")" "$FORCE" || die "nothing was changed"
    VERSION_CHECKED=1
}

# ---------------------------------------------------------------------------------------------
# Bootstrap: this script was downloaded on its own. Fetch the release it belongs to and run the
# installer inside it.

if [ ! -f "$SRC_DIR/agern.jar" ] || [ ! -f "$SRC_DIR/VERSION" ]; then
    if [ -n "$WANT_VERSION" ] && ! [[ $WANT_VERSION =~ $SEMVER_RE ]]; then die "not a version: $WANT_VERSION"; fi
    [ "$ALLOW_UNSIGNED" = 0 ] || die "--allow-unsigned is only for an unpacked release; downloads are always verified"
    command -v curl >/dev/null 2>&1 || die "curl is required"
    command -v tar >/dev/null 2>&1 || die "tar is required"
    need_signers
    base=${AGERN_RELEASE_BASE_URL:-$DEFAULT_BASE}
    base=${base%/}
    if [ -n "$WANT_VERSION" ]; then dl="$base/download/v$WANT_VERSION"; else dl="$base/latest/download"; fi
    tmp=$(mktemp -d "${TMPDIR:-/tmp}/agern-install.XXXXXX")
    trap 'rm -rf "$tmp"' EXIT
    rel="$tmp/release"
    mkdir "$rel"
    for f in MANIFEST MANIFEST.sig; do
        info "fetching $dl/$f"
        curl -fsSL --retry 3 --max-filesize "$RELEASE_MANIFEST_MAX" -o "$rel/$f" "$dl/$f" || die "download failed: $dl/$f"
    done
    verify_manifest "$rel/MANIFEST" "$rel/MANIFEST.sig" "$SIGNERS" || die "$dl is not a release signed by a trusted key; nothing was changed"
    check_release "$WANT_VERSION" || die "nothing was changed"
    version=$M_VERSION
    info "release $version, built $M_DATE from commit $M_COMMIT (signature OK)"
    not_older "$version" "$M_DATE"
    tarball="agern-$version.tar.gz"
    manifest_file "$tarball" || die "nothing was changed"
    info "downloading $dl/$tarball"
    curl -fsSL --retry 3 --max-filesize "$M_SIZE" -o "$rel/$tarball" "$dl/$tarball" || die "download failed: $dl/$tarball"
    verify_file "$rel/$tarball" "$tarball" || die "nothing was changed"
    mkdir "$tmp/x"
    tar -xzf "$rel/$tarball" -C "$tmp/x" || die "cannot unpack $tarball"
    [ -f "$tmp/x/agern-$version/install.sh" ] || die "$tarball does not look like an Agern release"
    args=(--release-dir "$rel" --signers "$SIGNERS" --version-checked)
    [ "$UPGRADE" = 1 ] && args+=(--upgrade)
    bash "$tmp/x/agern-$version/install.sh" "${args[@]}"
    exit $?
fi

VERSION=$(tr -d '[:space:]' <"$SRC_DIR/VERSION")
[[ $VERSION =~ $SEMVER_RE ]] || die "bad VERSION file: $VERSION"
if [ -n "$WANT_VERSION" ] && [ "$WANT_VERSION" != "$VERSION" ]; then
    die "this is release $VERSION, not $WANT_VERSION"
fi

# Unpacked release: it must come with the signed release it was unpacked from, or be allowed explicitly.
if [ -n "$RELEASE_DIR" ]; then
    RELEASE_DIR=$(cd -P "$RELEASE_DIR" && pwd -P) || die "no directory $RELEASE_DIR"
    need_signers
    verify_manifest "$RELEASE_DIR/MANIFEST" "$RELEASE_DIR/MANIFEST.sig" "$SIGNERS" || die "nothing was changed"
    check_release "$VERSION" || die "nothing was changed"
    verify_file "$RELEASE_DIR/agern-$VERSION.tar.gz" "agern-$VERSION.tar.gz" || die "nothing was changed"
    not_older "$VERSION" "$M_DATE"
elif [ "$ALLOW_UNSIGNED" = 1 ]; then
    warn "=================================================================="
    warn "INSTALLING WITHOUT A SIGNATURE CHECK (--allow-unsigned)"
    warn "Nothing proves who built the files in $SRC_DIR."
    warn "Continue only with a release you verified or built yourself."
    warn "=================================================================="
    not_older "$VERSION" ""
else
    die "this unpacked release was not verified; nothing was changed. Use 'agern upgrade', or run install.sh on its own with --signers (docs/INSTALL-LINUX.md, \"Release signatures\"), or add --allow-unsigned for a release you verified or built yourself"
fi

# ---------------------------------------------------------------------------------------------
# Settings: explicit environment > existing <prefix>/agern.conf > defaults.

env_conf_dir=${AGERN_CONF_DIR:-}
env_env_file=${AGERN_ENV_FILE:-}
env_data_dir=${AGERN_DATA_DIR:-}
env_log_dir=${AGERN_LOG_DIR:-}
env_user=${AGERN_USER:-}
env_service=${AGERN_SERVICE:-}
unset AGERN_ENV_FILE AGERN_DATA_DIR AGERN_LOG_DIR AGERN_USER AGERN_SERVICE
if [ -r "$PREFIX/agern.conf" ]; then
    if ! trusted_path "$PREFIX" || ! trusted_path "$PREFIX/agern.conf"; then
        die "not reading $PREFIX/agern.conf: it and $PREFIX must belong to $(id -un) and not be writable by group or others"
    fi
    # shellcheck source=/dev/null
    . "$PREFIX/agern.conf"
elif [ "$UPGRADE" = 1 ]; then
    die "no existing installation under $PREFIX"
fi

if [ "$IS_ROOT" = 1 ]; then
    d_conf=/etc/agern
    d_user=agern
    if [ "$OS" = Darwin ]; then
        d_data=/usr/local/var/agern
        d_log=/usr/local/var/log/agern
        d_service=launchd
    else
        d_data=/var/lib/agern
        d_log=/var/log/agern
        if command -v systemctl >/dev/null 2>&1 && [ -d /run/systemd/system ]; then d_service=systemd; else d_service=none; fi
    fi
else
    d_conf="$PREFIX/etc"
    d_data="$PREFIX/data"
    d_log="$PREFIX/log"
    d_user=$(id -un)
    d_service=none
fi

if [ -n "$env_env_file" ]; then ENV_FILE=$env_env_file
elif [ -n "$env_conf_dir" ]; then ENV_FILE="$env_conf_dir/agern.env"
else ENV_FILE=${AGERN_ENV_FILE:-$d_conf/agern.env}; fi
DATA_DIR=${env_data_dir:-${AGERN_DATA_DIR:-$d_data}}
LOG_DIR=${env_log_dir:-${AGERN_LOG_DIR:-$d_log}}
SVC_USER=${env_user:-${AGERN_USER:-$d_user}}
SERVICE=${env_service:-${AGERN_SERVICE:-$d_service}}

[ "$SVC_USER" != root ] || die "the service user must not be root (agents run as that user)"
case $SERVICE in systemd | launchd | none) ;; *) die "AGERN_SERVICE must be systemd, launchd or none" ;; esac
if [ "$SERVICE" != none ] && [ "$IS_ROOT" = 0 ]; then die "registering a $SERVICE service needs root"; fi
if [ "$IS_ROOT" = 0 ] && [ "$SVC_USER" != "$(id -un)" ]; then die "without root the service user can only be $(id -un)"; fi

if [ "$OS" = Darwin ]; then
    d_path=/opt/homebrew/bin:/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin
else
    d_path=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin
fi
SERVICE_PATH=${AGERN_SERVICE_PATH:-$d_path}

info "installing Agern $VERSION into $PREFIX (service user $SVC_USER, service manager $SERVICE)"

# ---------------------------------------------------------------------------------------------
# Prerequisites (warnings only — 'agern doctor' checks everything in detail)

java_bin=${JAVA_HOME:+$JAVA_HOME/bin/java}
[ -n "$java_bin" ] && [ -x "$java_bin" ] || java_bin=$(command -v java || true)
if [ -z "$java_bin" ]; then
    warn "java not found; Agern needs Java 17+ (set AGERN_JAVA in $ENV_FILE if it is not on the PATH)"
fi
command -v curl >/dev/null 2>&1 || warn "curl not found; 'agern upgrade' needs it"
command -v ssh-keygen >/dev/null 2>&1 || warn "ssh-keygen not found; 'agern upgrade' needs it to verify releases (package openssh-client)"

# ---------------------------------------------------------------------------------------------
# Service user (root only)

if [ "$IS_ROOT" = 1 ] && ! id "$SVC_USER" >/dev/null 2>&1; then
    info "creating system user $SVC_USER"
    if [ "$OS" = Darwin ]; then
        used=$( (dscl . -list /Users UniqueID; dscl . -list /Groups PrimaryGroupID) | awk '{print $2}')
        new_id=""
        for i in $(seq 499 -1 400); do
            if ! printf '%s\n' "$used" | grep -qx "$i"; then new_id=$i; break; fi
        done
        [ -n "$new_id" ] || die "no free id in 400-499 for the $SVC_USER user"
        if ! dscl . -read "/Groups/$SVC_USER" >/dev/null 2>&1; then
            dscl . -create "/Groups/$SVC_USER"
            dscl . -create "/Groups/$SVC_USER" PrimaryGroupID "$new_id"
            dscl . -create "/Groups/$SVC_USER" RealName "Agern"
            dscl . -create "/Groups/$SVC_USER" Password '*'
        fi
        gid=$(dscl . -read "/Groups/$SVC_USER" PrimaryGroupID | awk '{print $2}')
        dscl . -create "/Users/$SVC_USER"
        dscl . -create "/Users/$SVC_USER" UniqueID "$new_id"
        dscl . -create "/Users/$SVC_USER" PrimaryGroupID "$gid"
        dscl . -create "/Users/$SVC_USER" UserShell /usr/bin/false
        dscl . -create "/Users/$SVC_USER" NFSHomeDirectory "$DATA_DIR"
        dscl . -create "/Users/$SVC_USER" RealName "Agern"
        dscl . -create "/Users/$SVC_USER" Password '*'
        dscl . -create "/Users/$SVC_USER" IsHidden 1
    else
        nologin=/usr/sbin/nologin
        [ -x "$nologin" ] || nologin=/sbin/nologin
        getent group "$SVC_USER" >/dev/null 2>&1 || groupadd --system "$SVC_USER"
        useradd --system --gid "$SVC_USER" --home-dir "$DATA_DIR" --no-create-home \
            --shell "$nologin" --comment "Agern" "$SVC_USER"
    fi
fi
SVC_GROUP=$(id -gn "$SVC_USER")

# ---------------------------------------------------------------------------------------------
# Files

umask 022
mkdir -p "$PREFIX/versions" "$PREFIX/bin" "$PREFIX/run"
dest="$PREFIX/versions/$VERSION"
staging="$PREFIX/versions/.staging-$VERSION.$$"
rm -rf "$staging"
mkdir -p "$staging/service"
cp "$SRC_DIR/agern.jar" "$SRC_DIR/VERSION" "$staging/"
cp "$SRC_DIR/agern" "$SRC_DIR/install.sh" "$staging/"
cp "$SRC_DIR/BUILD" "$SRC_DIR/release-signers" "$staging/"
cp "$SRC_DIR/.env.example" "$staging/env.example"
cp "$SRC_DIR"/service/* "$staging/service/"
chmod 0644 "$staging/agern.jar" "$staging/VERSION" "$staging/BUILD" "$staging/release-signers" "$staging/env.example" "$staging"/service/*
chmod 0755 "$staging/agern" "$staging/install.sh"
if [ -n "$RELEASE_DIR" ]; then
    # Kept so that 'agern rollback' can verify this version again.
    mkdir "$staging/release"
    cp "$RELEASE_DIR/MANIFEST" "$RELEASE_DIR/MANIFEST.sig" "$RELEASE_DIR/agern-$VERSION.tar.gz" "$staging/release/"
    chmod 0644 "$staging"/release/*
fi
if [ "$(readlink "$PREFIX/current" 2>/dev/null || true)" = "versions/$VERSION" ]; then
    # Reinstalling the running version: replace its files in place.
    rm -rf "$dest.old"
    [ -d "$dest" ] && mv "$dest" "$dest.old"
    mv "$staging" "$dest"
    rm -rf "$dest.old"
else
    rm -rf "$dest"
    mv "$staging" "$dest"
fi
if [ "$IS_ROOT" = 1 ]; then
    # Code is root-owned and read-only to the service user (and thus to agents).
    chown -R root "$PREFIX/versions" "$PREFIX/bin"
fi

mkdir -p "$DATA_DIR" "$LOG_DIR"
chmod 0750 "$DATA_DIR" "$LOG_DIR"
if [ "$IS_ROOT" = 1 ]; then
    chown "$SVC_USER:$SVC_GROUP" "$DATA_DIR" "$LOG_DIR"
    # Root writes the pid file and signals the process in it, so the service user must not be able to
    # replace it. Earlier installers gave the directory to that user.
    [ ! -L "$PREFIX/run" ] || die "$PREFIX/run is a symbolic link"
    chown 0 "$PREFIX/run"
    chmod 0755 "$PREFIX/run"
fi

cat >"$PREFIX/agern.conf.tmp" <<EOF
# Written by install.sh — paths of this Agern installation (read by the agern command).
AGERN_ENV_FILE='$ENV_FILE'
AGERN_DATA_DIR='$DATA_DIR'
AGERN_LOG_DIR='$LOG_DIR'
AGERN_USER='$SVC_USER'
AGERN_SERVICE='$SERVICE'
EOF
chmod 0644 "$PREFIX/agern.conf.tmp"
mv "$PREFIX/agern.conf.tmp" "$PREFIX/agern.conf"

# ---------------------------------------------------------------------------------------------
# Configuration file: created once, never overwritten.

FIRST_INSTALL=0
if [ ! -e "$ENV_FILE" ]; then
    FIRST_INSTALL=1
    conf_dir=$(dirname "$ENV_FILE")
    mkdir -p "$conf_dir"
    chmod 0755 "$conf_dir"
    if command -v openssl >/dev/null 2>&1; then
        AGERN_NEW_KEY=$(openssl rand -base64 32)
    else
        AGERN_NEW_KEY=$(head -c 32 /dev/urandom | base64 | tr -d '\n')
    fi
    [ ${#AGERN_NEW_KEY} -eq 44 ] || die "could not generate a master key"
    export AGERN_NEW_KEY AGERN_NEW_DATA_DIR="$DATA_DIR"
    (
        umask 077
        # The key travels through the environment, not the argument list.
        awk '
            /^FACTORY_MASTER_KEY=/ { print "FACTORY_MASTER_KEY=" ENVIRON["AGERN_NEW_KEY"]; next }
            /^FACTORY_DATA_DIR=/   { print "FACTORY_DATA_DIR=" ENVIRON["AGERN_NEW_DATA_DIR"]; next }
            { print }
        ' "$SRC_DIR/.env.example" >"$ENV_FILE.tmp"
        cat >>"$ENV_FILE.tmp" <<'EOF'

# --- Installation -----------------------------------------------------------------------------
# Java used by the service (default: $JAVA_HOME/bin/java, then java on the PATH).
# AGERN_JAVA=/usr/lib/jvm/java-17-openjdk/bin/java
# Extra JVM options.
# AGERN_JAVA_OPTS=-Xmx2g
EOF
        mv "$ENV_FILE.tmp" "$ENV_FILE"
    )
    unset AGERN_NEW_KEY
    grep -q '^FACTORY_MASTER_KEY=.\{44\}$' "$ENV_FILE" || die "$ENV_FILE has no master key (bad .env.example?)"
    info "created $ENV_FILE with a new FACTORY_MASTER_KEY (back it up: losing it makes stored credentials unreadable)"
fi
chmod 0600 "$ENV_FILE"
if [ "$IS_ROOT" = 1 ]; then
    if [ "$SERVICE" = systemd ]; then
        chown root:root "$ENV_FILE"          # read by systemd (EnvironmentFile), not by the service user
    elif [ "$SVC_GROUP" = "$SVC_USER" ]; then
        chown "root:$SVC_GROUP" "$ENV_FILE"  # read by 'agern run' as the service user, written only by root
        chmod 0640 "$ENV_FILE"
    else
        chown "$SVC_USER:$SVC_GROUP" "$ENV_FILE"   # a shared group must not read it; only ever parsed as data
    fi
fi

# ---------------------------------------------------------------------------------------------
# Service registration

render() { # render TEMPLATE > output
    sed -e "s|@PREFIX@|$PREFIX|g" -e "s|@USER@|$SVC_USER|g" -e "s|@GROUP@|$SVC_GROUP|g" \
        -e "s|@ENV_FILE@|$ENV_FILE|g" -e "s|@DATA_DIR@|$DATA_DIR|g" -e "s|@LOG_DIR@|$LOG_DIR|g" \
        -e "s|@PATH@|$SERVICE_PATH|g" -e "s|@LABEL@|$LAUNCHD_LABEL|g" "$1"
}

case $SERVICE in
    systemd)
        unit=/etc/systemd/system/agern.service
        render "$dest/service/agern.service" >"$unit.tmp"
        if ! cmp -s "$unit.tmp" "$unit"; then
            mv "$unit.tmp" "$unit"
            chmod 0644 "$unit"
            systemctl daemon-reload
            info "installed $unit"
        else
            rm -f "$unit.tmp"
        fi
        systemctl enable agern.service >/dev/null
        ;;
    launchd)
        plist="/Library/LaunchDaemons/$LAUNCHD_LABEL.plist"
        render "$dest/service/$LAUNCHD_LABEL.plist" >"$plist.tmp"
        if ! cmp -s "$plist.tmp" "$plist"; then
            mv "$plist.tmp" "$plist"
            chown root:wheel "$plist"
            chmod 0644 "$plist"
            # A loaded daemon keeps its old definition until it is unloaded.
            if launchctl print "system/$LAUNCHD_LABEL" >/dev/null 2>&1; then
                launchctl bootout "system/$LAUNCHD_LABEL" || true
            fi
            info "installed $plist"
        else
            rm -f "$plist.tmp"
        fi
        ;;
esac

if [ "$IS_ROOT" = 1 ] && [ -d /usr/local/bin ] && [ "${AGERN_LINK_BIN:-1}" = 1 ]; then
    ln -sfn "$PREFIX/bin/agern" /usr/local/bin/agern
fi

# ---------------------------------------------------------------------------------------------
# Activate

if [ "$FIRST_INSTALL" = 1 ]; then
    "$dest/agern" activate "$VERSION" --no-start
    agern_cmd="$PREFIX/bin/agern"
    [ -L /usr/local/bin/agern ] && agern_cmd=agern
    sudo_=""
    [ "$IS_ROOT" = 1 ] && sudo_="sudo "
    cat <<EOF

Agern $VERSION is installed. Next steps:

  1. Create the PostgreSQL role and database (native PostgreSQL 16), e.g. on Linux:
       sudo -u postgres createuser --pwprompt factory
       sudo -u postgres createdb --owner=factory factory
  2. Edit $ENV_FILE: FACTORY_DB_PASSWORD, FACTORY_PUBLIC_URL (the https:// URL
     people type; a reverse proxy serves it, docs/INSTALL-LINUX.md section 7), FACTORY_GITHUB_ORG, FACTORY_ADMINS, FACTORY_AUTH.
  3. Make sure 'claude', 'git' and 'gh' are installed for the service (on its PATH:
     $SERVICE_PATH, or set FACTORY_AGENT_PATH).
  4. ${sudo_}$agern_cmd doctor
  5. ${sudo_}$agern_cmd start

EOF
else
    "$dest/agern" activate "$VERSION"
fi
