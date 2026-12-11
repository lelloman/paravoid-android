# Fucina internal Maven publication

Internal apps consume Paravoid from Fucina's private Maven registry
(`https://fucina.homelab/api/packages/lelloman/maven`) by coordinates, not from a
sibling checkout. These are development builds of pushed commits, not public
releases: the version is the commit's 12-character hash, and `CHANGELOG.md`
release rules (dated section, migration notes, tag) apply only to the future
public JitPack releases described in [JITPACK.md](JITPACK.md).

## Publish a revision

```sh
git fetch origin
ANDROID_HOME=~/Android/Sdk bash release-tests/fucina-publish.sh --dry-run <revision>
ANDROID_HOME=~/Android/Sdk bash release-tests/fucina-publish.sh <revision>
```

`<revision>` defaults to `HEAD` and must be on `origin/master`. The script exports
that commit with `git archive`, stages all its modules with the revision's own
build (so older pinned revisions publish unchanged), and builds the standalone
consumer in `release-tests/consumer` against the staged files only. Then it uploads
them as `com.lelloman.paravoid:<module>:<hash>`, including the plugin markers.
Fucina generates checksums and `maven-metadata.xml`. A published version is never
replaced: the script refuses a version that already exists.

The token comes from `FUCINA_MAVEN_TOKEN`, `FUCINA_MAVEN_TOKEN_FILE` or
`~/.config/fucina/lellodesign-maven-publish.token`, a package write token for the
`lelloman` owner. It is passed to curl on stdin, never as an argument.

## Consume it (Kotlin DSL)

The registry is private: builds need LAN or VPN access, Fucina's CA in the trust
store, and a read token. Route only Paravoid (and other `com.lelloman` packages)
to Fucina:

```kotlin
// settings.gradle.kts
val fucinaToken = providers.environmentVariable("FUCINA_MAVEN_TOKEN").orNull
    ?: providers.environmentVariable("FUCINA_MAVEN_TOKEN_FILE").orNull?.let { file(it).readText().trim() }
    ?: file(System.getProperty("user.home") + "/.config/fucina/lellodesign-maven-consume.token")
        .takeIf { it.isFile }?.readText()?.trim()

pluginManagement {
    repositories {
        exclusiveContent {
            forRepository {
                maven("https://fucina.homelab/api/packages/lelloman/maven") {
                    name = "Fucina"
                    credentials { username = "lelloman"; password = /* same token lookup */ }
                }
            }
            filter { includeGroupByRegex("com\\.lelloman\\.paravoid(\\..*)?") }
        }
        google(); mavenCentral(); gradlePluginPortal()
    }
}
// dependencyResolutionManagement: the same exclusiveContent block for the libraries.
```

```kotlin
// app/build.gradle.kts
plugins { id("com.lelloman.paravoid") version "8e29d356e02b" }
dependencies { add("paravoidAndroidImplementation", "com.lelloman.paravoid:paravoid-runtime:8e29d356e02b") }
```

Use one version for the plugin and every Paravoid library. The plugin markers
(`com.lelloman.paravoid`, `.module`, `.shell`, `.hilt`, `.work`) resolve through
the normal `plugins {}` block; no `resolutionStrategy` is needed.

To test unpublished Paravoid changes in an app, publish a pushed revision or use
Gradle's `--include-build` on the command line for a one-off local build; do not
commit paths to a Paravoid checkout.
