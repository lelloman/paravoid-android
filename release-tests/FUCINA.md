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

`<revision>` defaults to `HEAD` and must be on `origin/master`; revisions from
`8fe6b8f` on (the first with local staging) can be published. The script exports
that commit with `git archive`, stages the nine listed modules it has with the
revision's own build, and builds that revision's standalone consumer
(`release-tests/consumer`) against the staged files only, resolving plugins through
their markers as apps do. Then it uploads them as
`com.lelloman.paravoid:<module>:<hash>`: libraries first, plugin markers last, the
`com.lelloman.paravoid` marker at the very end. Fucina generates checksums and
`maven-metadata.xml`. A version whose main marker exists is complete and is never
replaced; if an upload fails midway, delete the partial version from Fucina's
package settings and run the script again. A new publishable module must be added
to the script's list.

The token comes from `FUCINA_MAVEN_PUBLISH_TOKEN`, `FUCINA_MAVEN_PUBLISH_TOKEN_FILE`
or `~/.config/fucina/lellodesign-maven-publish.token`, a package write token for the
`lelloman` owner (`FUCINA_MAVEN_TOKEN` is the read token apps use and is ignored
here). It is passed to curl on stdin, never as an argument, and the Gradle builds
do not see it.

## Toolchain variants

Compiled bytes depend on the toolchain, not only on the source. Shells record a hash
of their runtime classes, so a payload must use Paravoid compiled exactly as its
installed shell's was; and Groovy plugins compiled by Gradle 8 (Groovy 3) fail under
Gradle 9 (Groovy 4). The plain `<hash>` version is built with the revision's own
wrapper on JDK 21 and AGP 8.13's default build-tools 35.0.0 (whose `aidl` output differs
from 36.0.0's). Other toolchains are published as suffixed versions of the same
revision, set with `JAVA_HOME`, `PARAVOID_GRADLE` and `PARAVOID_BUILD_TOOLS`:

| Version | Toolchain | For |
| --- | --- | --- |
| `<hash>` | revision's wrapper (Gradle 8.13), JDK 21 | Gradle 8 apps |
| `<hash>-jdk17` | revision's wrapper, JDK 17 | shells built from source with JDK 17 |
| `<hash>-gradle9` | Gradle 9.1, JDK 21 | Gradle 9 apps |
| `<hash>-gradle9-bt36` | Gradle 9.1, JDK 21, build-tools 36.0.0 | Gradle 9 shells built from source with AGP 9 |

```sh
JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64 PARAVOID_VERSION=<hash>-jdk17 \
  bash release-tests/fucina-publish.sh <revision>
PARAVOID_GRADLE=/path/to/gradle-9.1.0/bin/gradle PARAVOID_VERSION=<hash>-gradle9 \
  bash release-tests/fucina-publish.sh <revision>
```

A shell built from Fucina artifacts records their bytes, so its payloads keep using
the version the shell was built with. The `-jdk17` variant bridges shells that were
built from source before the move to Fucina; their next shell can use the plain version.

## Consume it (Kotlin DSL)

The registry is private: builds need LAN or VPN access, Fucina's CA in the trust
store, and a read token. Route only Paravoid's groups to Fucina:

```kotlin
// settings.gradle.kts
// Token lookup (repeat it in each block: settings blocks cannot share declarations):
// providers.environmentVariable("FUCINA_MAVEN_TOKEN").orNull?.takeIf { it.isNotBlank() }
//     ?: providers.environmentVariable("FUCINA_MAVEN_TOKEN_FILE").orNull?.let { File(it) }
//         ?.takeIf { it.isFile }?.readText()?.trim()
//     ?: File(System.getProperty("user.home"), ".config/fucina/lellodesign-maven-consume.token")
//         .takeIf { it.isFile }?.readText()?.trim()

pluginManagement {
    repositories {
        exclusiveContent {
            forRepository {
                maven("https://fucina.homelab/api/packages/lelloman/maven") {
                    name = "Fucina"
                    credentials { username = "lelloman"; password = /* token lookup above */ }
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
