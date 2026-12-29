#!/usr/bin/env bash
# Sign a release offline: the last step of a release, on the machine of the person who holds a
# release key. Nothing on GitHub or in CI can do this.
#
#   scripts/sign-release.sh --key KEY <version>                    download the draft release's files,
#                                                                  check, show, sign, upload
#   scripts/sign-release.sh --key KEY --assets DIR <version>       use the files in DIR; writes
#                                                                  MANIFEST and MANIFEST.sig there and
#                                                                  uploads nothing
#
# KEY is what 'ssh-keygen -Y sign -f' takes: a private key file, the key handle of a FIDO key
# (ssh-ed25519-sk; touch the key when it blinks), or a .pub file whose private key is in ssh-agent.
# AGERN_SIGNING_KEY may name it instead.
#
# Run it in an up-to-date checkout that has the tag v<version>. It refuses unless
#   - the tag is on origin/main and is the same on origin (not with --assets), and the release is a draft;
#   - the release has exactly the expected files;
#   - package and tarball are for this version and commit, contain no unexpected file, and every script,
#     unit and key file in them is byte for byte the one in the tag;
#   - the key is listed in packaging/release-signers at the tag.
# The server itself (agern.jar) is built by CI and cannot be compared with the tag; the script only
# checks that both packages carry the same one. Then it shows version, commit and hashes, and signs
# after you typed the version. The release stays a draft: publish it yourself afterwards.
#
# Needs git, ssh-keygen (OpenSSH 8.2 or newer), tar, dpkg-deb (macOS: brew install dpkg), and gh unless
# --assets is used.

# shellcheck disable=SC2015 # 'test && test || die'
set -euo pipefail

die() { printf 'sign-release: error: %s\n' "$*" >&2; exit 1; }
warn() { printf 'sign-release: warning: %s\n' "$*" >&2; }
info() { printf 'sign-release: %s\n' "$*"; }

KEY=${AGERN_SIGNING_KEY:-}
ASSETS=""
VERSION=""
REMOTE=${AGERN_RELEASE_REMOTE:-origin}
while [ $# -gt 0 ]; do
    case $1 in
        --key) shift; KEY=${1:?--key needs a file} ;;
        --assets) shift; ASSETS=${1:?--assets needs a directory} ;;
        -h | --help) sed -n '2,/^$/p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
        -*) die "unknown option $1" ;;
        *) [ -z "$VERSION" ] || die "only one version, please"; VERSION=${1#v} ;;
    esac
    shift
done
[ -n "$VERSION" ] && [ -n "$KEY" ] || die "usage: scripts/sign-release.sh --key KEY [--assets DIR] <version>"
[ -f "$KEY" ] || die "no key file $KEY"
[ -z "$ASSETS" ] || ASSETS=$(cd -P "$ASSETS" && pwd -P)
case $KEY in /*) ;; *) KEY="$(pwd -P)/$KEY" ;; esac

cd "$(git rev-parse --show-toplevel 2>/dev/null)" || die "not inside a git repository"
# The verification an installed Agern does (names, manifest format, signature check).
eval "$(sed -n '/^# >>> release verification >>>/,/^# <<< release verification <<</p' packaging/agern)"
[[ $VERSION =~ $RELEASE_SEMVER_RE ]] || die "'$VERSION' is not a release version"
for t in ssh-keygen tar dpkg-deb; do command -v "$t" >/dev/null 2>&1 || die "$t not found"; done

TAG="v$VERSION"
COMMIT=$(git rev-parse -q --verify "refs/tags/$TAG^{commit}") || die "no tag $TAG here (git fetch --tags)"
DATE=$(TZ=UTC git log -1 --format=%cd --date=format-local:%Y-%m-%dT%H:%M:%SZ "$COMMIT")

umask 077
TMP=$(mktemp -d "${TMPDIR:-/tmp}/agern-sign.XXXXXX")
trap 'rm -rf "$TMP"' EXIT

TARBALL="agern-$VERSION.tar.gz"
DEB="agern_${VERSION}_all.deb"
# Same rule as semver_to_deb in packaging/agern.
case $VERSION in *-*) DEB_VERSION="${VERSION%%-*}~${VERSION#*-}" ;; *) DEB_VERSION=$VERSION ;; esac
PDF="agern-manual-$VERSION.pdf"

# --- the files ---------------------------------------------------------------------------------
if [ -n "$ASSETS" ]; then
    DIR=$ASSETS
else
    command -v gh >/dev/null 2>&1 || die "gh not found (or use --assets)"
    git fetch --quiet "$REMOTE" main || die "git fetch $REMOTE main failed"
    git merge-base --is-ancestor "$COMMIT" FETCH_HEAD || die "$TAG ($COMMIT) is not on $REMOTE/main"
    remote_commit=$(git ls-remote "$REMOTE" "refs/tags/$TAG^{}" | cut -f1)
    [ -n "$remote_commit" ] || remote_commit=$(git ls-remote "$REMOTE" "refs/tags/$TAG" | cut -f1)
    [ "$remote_commit" = "$COMMIT" ] || die "$TAG is $COMMIT here but ${remote_commit:-missing} on $REMOTE"
    [ "$(gh release view "$TAG" --json isDraft --jq .isDraft)" = true ] || die "release $TAG is not a draft; only drafts are signed"
    DIR="$TMP/assets"
    mkdir "$DIR"
    info "downloading the draft release $TAG"
    gh release download "$TAG" --dir "$DIR" || die "download failed"
fi

for f in "$TARBALL" "$DEB" install.sh SHA256SUMS; do
    [ -f "$DIR/$f" ] && [ ! -L "$DIR/$f" ] || die "the release has no $f"
done
FILES=("$TARBALL" "$DEB" install.sh)
for p in "$DIR"/* "$DIR"/.[!.]*; do
    [ -e "$p" ] || continue
    f=${p##*/}
    case $f in
        "$TARBALL" | "$DEB" | install.sh | SHA256SUMS) ;;
        MANIFEST | MANIFEST.sig) info "note: the existing $f is replaced" ;;
        "$PDF") FILES+=("$PDF") ;;
        *) die "unexpected file $f in the release" ;;
    esac
done

# --- the contents against the tag ----------------------------------------------------------------
# archive_cat TAR PATH / archive_check TAR — archives are only listed and read to stdout, never unpacked.
archive_check() { # regular files and directories only, nothing twice
    ! tar -tvf "$1" | grep -qv '^[-d]' || die "$2 contains links or special files"
    [ -z "$(tar -tf "$1" | LC_ALL=C sort | uniq -d)" ] || die "$2 contains a file twice"
}
same_as_tag() { # same_as_tag TAR PATH REPO_PATH WHAT
    git cat-file -e "$COMMIT:$3" 2>/dev/null || die "$3 is not in $TAG"
    [ "$(tar -xOf "$1" "$2" | git hash-object --stdin)" = "$(git rev-parse "$COMMIT:$3")" ] || die "$4: $2 differs from $3 in $TAG"
}
check_stamp() { # check_stamp TAR DIR WHAT — VERSION and BUILD
    [ "$(tar -xOf "$1" "$2/VERSION")" = "$VERSION" ] || die "$3 is not version $VERSION"
    [ "$(tar -xOf "$1" "$2/BUILD")" = "date=$DATE"$'\n'"commit=$COMMIT" ] || die "$3 was not built from $COMMIT ($DATE)"
}

info "checking the contents against $TAG"
T="$TMP/tarball.tar"
gzip -dc "$DIR/$TARBALL" >"$T" || die "cannot read $TARBALL"
archive_check "$T" "$TARBALL"
N="agern-$VERSION"
while IFS= read -r p; do
    case $p in
        */ | "$N/agern.jar" | "$N/VERSION" | "$N/BUILD") ;;
        "$N/agern" | "$N/install.sh" | "$N/release-signers") same_as_tag "$T" "$p" "packaging/${p##*/}" "$TARBALL" ;;
        "$N/.env.example") same_as_tag "$T" "$p" .env.example "$TARBALL" ;;
        "$N/service/agern.service" | "$N/service/dk.egernet.agern.plist") same_as_tag "$T" "$p" "packaging/service/${p##*/}" "$TARBALL" ;;
        *) die "$TARBALL contains the unexpected file $p" ;;
    esac
done < <(tar -tf "$T")
check_stamp "$T" "$N" "$TARBALL"

D="$TMP/deb.tar"
dpkg-deb --fsys-tarfile "$DIR/$DEB" >"$D" || die "cannot read $DEB"
archive_check "$D" "$DEB"
S=./usr/share/agern
while IFS= read -r p; do
    case $p in
        */ | "$S/agern.jar" | "$S/VERSION" | "$S/BUILD") ;;
        ./usr/bin/agern | "$S/release-signers") same_as_tag "$D" "$p" "packaging/${p##*/}" "$DEB" ;;
        "$S/env.example") same_as_tag "$D" "$p" .env.example "$DEB" ;;
        ./usr/share/doc/agern/README.Debian | ./usr/lib/agern/runner-* | ./usr/lib/systemd/system/agern* | "$S/runner/runner.env")
            same_as_tag "$D" "$p" "packaging/deb/${p##*/}" "$DEB" ;;
        ./usr/lib/tmpfiles.d/agern.conf) same_as_tag "$D" "$p" packaging/deb/agern.tmpfiles "$DEB" ;;
        "$S/runner/containers.conf" | "$S/runner/storage.conf") same_as_tag "$D" "$p" "packaging/deb/runner-podman/${p##*/}" "$DEB" ;;
        "$S/agent-image/Containerfile" | "$S/agent-image/agern-agent") same_as_tag "$D" "$p" "packaging/agent-image/${p##*/}" "$DEB" ;;
        *) die "$DEB contains the unexpected file $p" ;;
    esac
done < <(tar -tf "$D")
check_stamp "$D" "$S" "$DEB"
C="$TMP/control.tar"
dpkg-deb --ctrl-tarfile "$DIR/$DEB" >"$C" || die "cannot read $DEB"
archive_check "$C" "$DEB (control)"
while IFS= read -r p; do
    case $p in
        */ | ./md5sums) ;;
        ./postinst | ./prerm | ./postrm) same_as_tag "$C" "$p" "packaging/deb/${p##*/}" "$DEB" ;;
        ./control)
            [ "$(tar -xOf "$C" ./control | grep -Ev '^(Version|Installed-Size):')" = "$(git show "$COMMIT:packaging/deb/control" | grep -Ev '^(Version|Installed-Size):')" ] ||
                die "$DEB: control differs from packaging/deb/control in $TAG" ;;
        *) die "$DEB contains the unexpected control file $p" ;;
    esac
done < <(tar -tf "$C")
[ "$(tar -xOf "$C" ./control | sed -n 's/^Version: //p')" = "$DEB_VERSION" ] || die "$DEB has another package version"

[ "$(git hash-object --stdin <"$DIR/install.sh")" = "$(git rev-parse "$COMMIT:packaging/install.sh")" ] || die "install.sh differs from the one in $TAG"
tar -xOf "$T" "$N/agern.jar" >"$TMP/a.jar"
tar -xOf "$D" "$S/agern.jar" >"$TMP/b.jar"
JAR_SHA=$(sha256_of "$TMP/a.jar")
[ -s "$TMP/a.jar" ] && [ "$JAR_SHA" = "$(sha256_of "$TMP/b.jar")" ] || die "the tarball and the package carry different agern.jar files"

# --- the manifest --------------------------------------------------------------------------------
M="$TMP/MANIFEST"
{
    printf 'format=1\nproduct=agern\nversion=%s\nchannel=%s\ndate=%s\ncommit=%s\n' \
        "$VERSION" "$(release_channel_of "$VERSION")" "$DATE" "$COMMIT"
    for f in "${FILES[@]}"; do
        printf 'file=%s %s %s\n' "$(sha256_of "$DIR/$f")" "$(($(wc -c <"$DIR/$f")))" "$f"
    done
} >"$M"

# The keys that hosts running this release, and the release before it, will accept.
mkdir "$TMP/signers"
git show "$COMMIT:packaging/release-signers" >"$TMP/signers/release-signers" 2>/dev/null || die "$TAG has no packaging/release-signers"
signers_ready "$TMP/signers/release-signers" || die "$TAG ships no usable release key; it must not be released"
FINGERPRINT=$(ssh-keygen -lf "$KEY") || die "cannot read $KEY"

printf '\n'
cat "$M"
printf '\nagern.jar  sha256 %s\n' "$JAR_SHA"
printf 'commit     %s\n' "$(git log -1 --format='%h %s (%an)' "$COMMIT")"
printf 'key        %s\n\n' "$FINGERPRINT"
info "all checks passed. Compare the commit with the one you meant to release and the hashes with the build's log."
printf 'Type the version (%s) to sign: ' "$VERSION"
IFS= read -r answer || answer=""
[ "$answer" = "$VERSION" ] || die "not confirmed; nothing was signed"

ssh-keygen -Y sign -f "$KEY" -n "$RELEASE_NAMESPACE" "$M" || die "signing failed"
verify_manifest "$M" "$M.sig" "$TMP/signers/release-signers" || die "the signature does not verify with the keys in $TAG (is this key in packaging/release-signers?)"
for f in "${FILES[@]}"; do verify_file "$DIR/$f" "$f" || die "$f changed while signing"; done

# Hosts verify with the keys of the version they run.
previous=$(git -c versionsort.suffix=- tag --list 'v[0-9]*' --merged "$COMMIT" --sort=-v:refname | grep -Fxv "$TAG" | head -n 1 || true)
if [ -n "$previous" ]; then
    mkdir "$TMP/previous"
    if ! git show "$previous:packaging/release-signers" >"$TMP/previous/release-signers" 2>/dev/null ||
        ! (verify_manifest "$M" "$M.sig" "$TMP/previous/release-signers") >/dev/null 2>&1; then
        warn "hosts on $previous do not trust this key: they cannot upgrade to $VERSION with 'agern upgrade' (docs/INSTALL-LINUX.md, \"Release signatures\")"
    fi
fi

if [ -n "$ASSETS" ]; then
    cp "$M" "$DIR/MANIFEST"
    cp "$M.sig" "$DIR/MANIFEST.sig"
    chmod 0644 "$DIR/MANIFEST" "$DIR/MANIFEST.sig"
    info "wrote $DIR/MANIFEST and $DIR/MANIFEST.sig"
    exit 0
fi
gh release upload "$TAG" "$M" "$M.sig" --clobber || die "upload failed"
info "signed and uploaded. The release is still a draft; publish it with:"
info "  gh release edit $TAG --draft=false"
