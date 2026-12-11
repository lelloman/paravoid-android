#!/usr/bin/env bash
# Publishes one pushed Paravoid revision to Fucina's private Maven registry as an
# internal development version, so apps depend on coordinates instead of a checkout.
#
# The revision is exported into a temporary directory and staged with its own build
# (so older pinned revisions publish unchanged), checked with the standalone consumer
# from this checkout, then the staged files are uploaded. See FUCINA.md.
set -euo pipefail
cd "$(dirname "$0")/.."
here=$PWD

usage() {
    cat <<'HELP'
Usage: release-tests/fucina-publish.sh [--dry-run] [REVISION]

Publishes REVISION (default HEAD) as com.lelloman.paravoid:*:<12-character commit hash>.
REVISION must already be on origin/master. Published versions are never replaced.

  --dry-run   Stage and verify with the consumer, but upload nothing.

Environment: ANDROID_HOME (required); FUCINA_MAVEN_TOKEN, FUCINA_MAVEN_TOKEN_FILE or
~/.config/fucina/lellodesign-maven-publish.token (package write token);
FUCINA_MAVEN_URL (default https://fucina.homelab/api/packages/lelloman/maven);
PARAVOID_VERSION overrides the version; PARAVOID_GRADLE_USER_HOME and
PARAVOID_OFFLINE=true as for the other release-tests scripts.
HELP
}

fail() { echo "$*" >&2; exit 1; }
dry_run=false; revision=HEAD
while (($#)); do
    case "$1" in
        --help|-h) usage; exit 0 ;;
        --dry-run) dry_run=true; shift ;;
        -*) fail "Unknown option: $1" ;;
        *) revision=$1; shift ;;
    esac
done
: "${ANDROID_HOME:?Set ANDROID_HOME to the Android SDK}"

commit=$(git rev-parse --verify --quiet "$revision^{commit}") || fail "Unknown revision: $revision"
git merge-base --is-ancestor "$commit" refs/remotes/origin/master \
    || fail "$commit is not on origin/master; publish only pushed revisions (git fetch origin first)."
version=${PARAVOID_VERSION:-${commit:0:12}}
[[ "$version" =~ ^[A-Za-z0-9][A-Za-z0-9._+-]*$ ]] || fail "Invalid version: $version"
group=com.lelloman.paravoid
registry=${FUCINA_MAVEN_URL:-https://fucina.homelab/api/packages/lelloman/maven}
registry=${registry%/}

token=${FUCINA_MAVEN_TOKEN:-}
if [[ -z "$token" && -n "${FUCINA_MAVEN_TOKEN_FILE:-}" ]]; then token=$(<"$FUCINA_MAVEN_TOKEN_FILE"); fi
if [[ -z "$token" && -r "$HOME/.config/fucina/lellodesign-maven-publish.token" ]]; then
    token=$(<"$HOME/.config/fucina/lellodesign-maven-publish.token")
fi
token=${token//[$'\r\n ']/}
$dry_run || [[ -n "$token" ]] || fail 'No Fucina package write token (see --help).'

# curl reads credentials from stdin so the token never appears in process arguments.
fucina() { printf 'user = "lelloman:%s"\n' "$token" | curl --silent --show-error -K - "$@"; }

probe="$registry/${group//.//}/paravoid-runtime/$version/paravoid-runtime-$version.pom"
if ! $dry_run; then
    status=$(fucina --output /dev/null --write-out '%{http_code}' "$probe")
    [[ "$status" == 404 ]] || fail "Version $version is already published (or the registry answered $status)."
fi

work=$(mktemp -d "${TMPDIR:-/tmp}/paravoid-fucina.XXXXXX")
trap 'rm -rf "$work"' EXIT
source_dir=$work/source; stage=$work/repository
mkdir -p "$source_dir" "$stage"
git archive "$commit" | tar -xf - -C "$source_dir"

common=(--no-daemon --max-workers=2 --console=plain
    "-PparavoidGroup=$group" "-PparavoidVersion=$version" "-PparavoidRepository=$stage")
if [[ -n "${PARAVOID_GRADLE_USER_HOME:-}" ]]; then common+=(--gradle-user-home "$PARAVOID_GRADLE_USER_HOME"); fi
if [[ "${PARAVOID_OFFLINE:-false}" == true ]]; then common+=(--offline); fi

# Older revisions predate some modules; publish the ones that revision has.
tasks=()
for module in paravoid-recovery-api paravoid-update-ipc paravoid-update-api paravoid-api \
        paravoid-contract paravoid-runtime paravoid-gradle-plugin paravoid-hilt paravoid-work; do
    [[ -d "$source_dir/$module" ]] && tasks+=(":$module:publishAllPublicationsToLocalStagingRepository")
done
echo "Staging $group:*:$version from $commit"
(cd "$source_dir" && chmod +x gradlew && ./gradlew "${common[@]}" "${tasks[@]}")

# The consumer resolves plugin markers and the runtime only from the staged repository.
consumer=$work/consumer
cp -r "$here/release-tests/consumer" "$consumer"
rm -rf "$consumer/build" "$consumer/.gradle"
python3 "$consumer/prepare.py"
"$here/gradlew" "${common[@]}" -p "$consumer" \
    assembleNormalDebug assembleParavoidAndroidDebug packageParavoidAndroidDebugParavoidVpk

# Fucina generates maven-metadata.xml and checksums itself.
mapfile -t files < <(cd "$stage" && find . -type f -path "*/$version/*" \
    ! -name '*.md5' ! -name '*.sha1' ! -name '*.sha256' ! -name '*.sha512' | sed 's|^\./||' | sort)
((${#files[@]})) || fail 'Nothing was staged.'
if $dry_run; then
    printf '%s\n' "${files[@]}"
    echo "Dry run: staged and verified ${#files[@]} files for $version; nothing uploaded."
    exit 0
fi
for file in "${files[@]}"; do
    status=$(fucina --output /dev/null --write-out '%{http_code}' --upload-file "$stage/$file" "$registry/$file")
    [[ "$status" == 2* ]] || fail "Upload of $file failed with HTTP $status; published files cannot be replaced, so fix and publish a new version."
done
status=$(fucina --output /dev/null --write-out '%{http_code}' "$probe")
[[ "$status" == 200 ]] || fail "Uploaded, but $probe answered $status."
echo "Published ${#files[@]} files as $group:*:$version ($commit)."
