#!/usr/bin/env bash
# Publishes one pushed Paravoid revision to Fucina's private Maven registry as an
# internal development version, so apps depend on coordinates instead of a checkout.
#
# The revision is exported into a temporary directory, staged with its own build and
# checked with the standalone consumer, then the staged files are uploaded. Revisions
# from 8fe6b8f on (the first with local staging) can be published. See FUCINA.md.
set -euo pipefail
cd "$(dirname "$0")/.."
here=$PWD

usage() {
    cat <<'HELP'
Usage: release-tests/fucina-publish.sh [--dry-run] [REVISION]

Publishes REVISION (default HEAD) as com.lelloman.paravoid:*:<12-character commit hash>.
REVISION must already be on origin/master. Published versions are never replaced.

  --dry-run   Stage and verify with the consumer, but upload nothing.

Environment: ANDROID_HOME (required); FUCINA_MAVEN_PUBLISH_TOKEN,
FUCINA_MAVEN_PUBLISH_TOKEN_FILE or ~/.config/fucina/lellodesign-maven-publish.token
(package write token; FUCINA_MAVEN_TOKEN is the read token apps use and is ignored);
FUCINA_MAVEN_URL (default https://fucina.homelab/api/packages/lelloman/maven);
PARAVOID_VERSION overrides the version; PARAVOID_GRADLE is an absolute Gradle executable
for staging and the consumer (default: the revision's wrapper); PARAVOID_BUILD_TOOLS pins the
build-tools (e.g. 36.0.0) of the Android modules; PARAVOID_GRADLE_USER_HOME and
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

token=${FUCINA_MAVEN_PUBLISH_TOKEN:-}
if [[ -z "$token" && -n "${FUCINA_MAVEN_PUBLISH_TOKEN_FILE:-}" ]]; then
    [[ -r "$FUCINA_MAVEN_PUBLISH_TOKEN_FILE" ]] || fail "Cannot read $FUCINA_MAVEN_PUBLISH_TOKEN_FILE."
    token=$(<"$FUCINA_MAVEN_PUBLISH_TOKEN_FILE")
fi
if [[ -z "$token" && -r "$HOME/.config/fucina/lellodesign-maven-publish.token" ]]; then
    token=$(<"$HOME/.config/fucina/lellodesign-maven-publish.token")
fi
token=${token//[$'\r\n ']/}
$dry_run || [[ -n "$token" ]] || fail 'No Fucina package write token (see --help).'

# curl reads credentials from stdin so the token never appears in process arguments.
fucina() { printf 'user = "lelloman:%s"\n' "$token" | curl --silent --show-error -K - "$@"; }
# The builds below must not see a write token.
unset FUCINA_MAVEN_PUBLISH_TOKEN FUCINA_MAVEN_PUBLISH_TOKEN_FILE

# The main plugin marker is uploaded last, so its presence means the version is complete.
probe_file="${group//.//}/$group.gradle.plugin/$version/$group.gradle.plugin-$version.pom"
probe="$registry/$probe_file"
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
if [[ -n "${PARAVOID_BUILD_TOOLS:-}" ]]; then
    [[ "$PARAVOID_BUILD_TOOLS" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || fail "Invalid PARAVOID_BUILD_TOOLS: $PARAVOID_BUILD_TOOLS"
    # AIDL output depends on the build-tools version, so a shell's AIDL classes pin it.
    printf '%s\n' 'allprojects {' \
        "    ['com.android.library', 'com.android.application'].each { id ->" \
        "        pluginManager.withPlugin(id) { android.buildToolsVersion = '$PARAVOID_BUILD_TOOLS' }" \
        '    }' '}' > "$work/build-tools.gradle"
    common+=(--init-script "$work/build-tools.gradle")
fi

# Older revisions predate some modules; publish the ones that revision has.
tasks=()
for module in paravoid-recovery-api paravoid-update-ipc paravoid-update-api paravoid-api \
        paravoid-contract paravoid-runtime paravoid-gradle-plugin paravoid-hilt paravoid-work; do
    [[ -d "$source_dir/$module" ]] && tasks+=(":$module:publishAllPublicationsToLocalStagingRepository")
done
echo "Staging $group:*:$version from $commit"
gradle=${PARAVOID_GRADLE:-}
(cd "$source_dir" && chmod +x gradlew && "${gradle:-./gradlew}" "${common[@]}" "${tasks[@]}")

# The consumer resolves the plugin markers and the runtime only from the staged repository.
# Prefer the revision's own consumer, which matches that revision's plugin DSL.
consumer=$work/consumer
if [[ -d "$source_dir/release-tests/consumer" ]]; then cp -r "$source_dir/release-tests/consumer" "$consumer"
else cp -r "$here/release-tests/consumer" "$consumer"; fi
rm -rf "$consumer/build" "$consumer/.gradle"
python3 "$consumer/prepare.py"
# Without -PparavoidGroup the consumer resolves plugins through their markers, as apps do.
consumer_args=()
for arg in "${common[@]}"; do [[ "$arg" == -PparavoidGroup=* ]] || consumer_args+=("$arg"); done
"${gradle:-$here/gradlew}" "${consumer_args[@]}" -p "$consumer" \
    assembleNormalDebug assembleParavoidAndroidDebug packageParavoidAndroidDebugParavoidVpk

# Fucina generates maven-metadata.xml and checksums itself. Upload libraries first, then the
# plugin markers, and the probe marker last.
mapfile -t staged < <(cd "$stage" && find . -type f -path "*/$version/*" \
    ! -name '*.md5' ! -name '*.sha1' ! -name '*.sha256' ! -name '*.sha512' | sed 's|^\./||' | sort)
((${#staged[@]})) || fail 'Nothing was staged.'
[[ " ${staged[*]} " == *" $probe_file "* ]] || fail "The main plugin marker was not staged: $probe_file"
files=()
for file in "${staged[@]}"; do [[ "$file" == *.gradle.plugin/* ]] || files+=("$file"); done
for file in "${staged[@]}"; do [[ "$file" != *.gradle.plugin/* || "$file" == "$probe_file" ]] || files+=("$file"); done
files+=("$probe_file")
if $dry_run; then
    printf '%s\n' "${files[@]}"
    echo "Dry run: staged and verified ${#files[@]} files for $version; nothing uploaded."
    exit 0
fi
for file in "${files[@]}"; do
    status=$(fucina --output /dev/null --write-out '%{http_code}' --upload-file "$stage/$file" "$registry/$file")
    [[ "$status" == 2* ]] || fail "Upload of $file failed with HTTP $status. The version is incomplete but not marked published: delete $group:*:$version from Fucina's package settings, then run this again."
done
status=$(fucina --output /dev/null --write-out '%{http_code}' "$probe")
[[ "$status" == 200 ]] || fail "Uploaded, but $probe answered $status."
echo "Published ${#files[@]} files as $group:*:$version ($commit)."
