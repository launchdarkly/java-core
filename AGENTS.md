# AGENTS.md

Notes for agents working in java-core. This file covers what is not obvious
from the code: how the packages depend on each other, the order in which they
release, and the platform limits on each package. Build basics are in
`CONTRIBUTING.md` and in each package's `CONTRIBUTING.md`.

## Packages and how they connect

Each directory under `lib/` is its own Gradle build with its own wrapper. There
is no root build. A package uses another package only as a published Maven
artifact, never from source. A change in `lib/shared/common` has no effect on
`lib/sdk/server` until common is released and server's pin is raised.

| Path | Artifact | Used by | Runs on |
|------|----------|---------|---------|
| `lib/shared/common` | `launchdarkly-java-sdk-common` | internal, server, server-ai, android-client-sdk | JVM 8+ and Android API 21+ |
| `lib/shared/internal` | `launchdarkly-java-sdk-internal` | server, android-client-sdk | JVM 8+ and Android API 21+ |
| `lib/shared/test-helpers` | `test-helpers` | tests of internal, server, the server contract tests, android-client-sdk JVM unit tests | JVM 8+ (tests only) |
| `lib/sdk/server` | `launchdarkly-java-server-sdk` | server-ai, redis-store, dynamodb-store, otel, applications | JVM 8+ |
| `lib/sdk/server-ai` | `launchdarkly-java-server-sdk-ai` | applications | JVM 8+ |
| `lib/java-server-sdk-redis-store` | `launchdarkly-java-server-sdk-redis-store` | applications, server contract tests | JVM 8+ |
| `lib/java-server-sdk-dynamodb-store` | `launchdarkly-java-server-sdk-dynamodb-store` | applications, server contract tests | JVM 8+ |
| `lib/java-server-sdk-otel` | `launchdarkly-java-server-sdk-otel` | applications | JVM 8+ |

Dependency edges, and the files that hold each pin:

```
internal        -> common                   lib/shared/internal/buildSrc/src/main/kotlin/Dependencies.kt
server          -> common, internal         lib/sdk/server/build.gradle (ext.versions)
server-ai       -> server (floor), common   lib/sdk/server-ai/build.gradle
redis-store     -> server (floor)           lib/java-server-sdk-redis-store/build.gradle
dynamodb-store  -> server (floor)           lib/java-server-sdk-dynamodb-store/build.gradle
otel            -> server (floor)           lib/java-server-sdk-otel/build.gradle
server contract-test service -> published redis-store, dynamodb-store, consul-store, test-helpers
                                            lib/sdk/server/contract-tests/service/build.gradle
android-client-sdk (other repo) -> common, internal
                                            launchdarkly-android-client-sdk/build.gradle
```

Server and Android also use `launchdarkly-logging` and `okhttp-eventsource`.
These come from the `launchdarkly/java-logging` and
`launchdarkly/okhttp-eventsource` repositories. They have the same platform
limits as common and internal, and they release on their own schedule.

The server's default jar embeds common and logging unshaded, because they are
part of its public API. It embeds internal and the other runtime dependencies
shaded. So a fix in common or internal reaches server users only through a
server release that raises the pin.

## Changes that span packages

Release order follows the edges above: common, then internal, then server,
then the packages that sit on server. android-client-sdk takes common and
internal in its own repository.

- **One PR per package.** A change that needs common and server is two PRs.
  The common PR merges and releases first. Then a server PR raises the pin and
  uses the new code. Do not put the downstream half in the same PR:
  - Release-please assigns a commit to every package whose files it touches,
    test files included. Each of those packages gets the changelog entry and a
    release, even if nothing in it changed for users.
  - The downstream build compiles against the published upstream artifact. Its
    code and tests in the same PR run against the old release.
- **Cross-package chains are sequential.** The downstream PR waits for the
  upstream release. Open it only after the artifact is on Maven Central. If
  the user asks for an early look, open it as a draft and say that CI stays
  red until the release.
- **Give the user the order at the start.** List each PR, the release it waits
  for, and the follow-up in other repositories (usually an android-client-sdk
  bump for common or internal changes).
- **How a release happens.** A merge to `main` makes release-please open or
  update a `chore(main): release <package> <version>` PR for each changed
  package. A person merges that PR, and the release workflow publishes to
  Maven Central. Agents do not merge release PRs. To check that a version is
  published:

  ```bash
  a=launchdarkly-java-sdk-internal v=1.14.1
  curl -sfI "https://repo1.maven.org/maven2/com/launchdarkly/$a/$v/$a-$v.pom" >/dev/null && echo published
  ```

- **Do not guess the next version.** Read it from the release PR or from Maven
  Central. A `feat:` bumps the minor version and a `fix:` bumps the patch
  version, so a guessed pin is often wrong.
- **Shared-library work lands on `main`.** The release workflow runs on pushes
  to `main`. Feature work in the server can live on a `feat/**` branch, but the
  common or internal changes it needs must merge to `main` and release first.
  Merging them into the feature branch means doing them again later.

## Keeping consumers current

Nothing raises Gradle dependency versions automatically. Dependabot covers
GitHub Actions only. Keep the pins current by hand:

- After common or internal releases, open a PR that raises server to the
  latest release of each. Tell the user that android-client-sdk needs the same
  bump in its repository.
- **Keep server's common pin at or above the common version that internal
  requires.** Server compiles against the higher version, which Gradle
  resolves from internal. But the `thin` jar copies common classes from
  `configurations.commonClasses`, which is not transitive and uses the version
  pinned in server. If that pin lags, the thin jar lacks common classes that
  server code uses.
- **server-ai, redis-store, dynamodb-store and otel pin the lowest server
  version they support, not the latest.** This pin is the minimum SDK version
  for customers. Raise it only when the package needs newer SDK API, and then
  only to the first release that has that API.
- The server contract-test service uses the published store packages, with
  their SDK dependency excluded. A store fix reaches the server contract tests
  only after the store releases and the version in
  `contract-tests/service/build.gradle` goes up.
- **A bump PR's title becomes the downstream changelog entry.** Name what
  changes for the downstream package's users, not the version bump. For
  example, use `fix: Stop sending an empty basis after a full transfer without
  a selector`, not `fix: Update launchdarkly-java-sdk-internal to 1.13.0`. A
  `chore:` title does not cause a release, so a bump that carries a fix or a
  CVE patch uses `fix:`.

## Platform limits

### Java 8 for every package

- All packages compile with `sourceCompatibility` and `targetCompatibility`
  1.8, and none sets `--release`. A build on JDK 11 or later compiles calls to
  Java 9+ APIs without error (`List.of`, `Optional.isEmpty`, `String.isBlank`,
  the `ByteBuffer` methods with covariant returns). Those calls fail on Java 8
  with `NoSuchMethodError`. Only a JDK 8 build catches them. Build with JDK 8,
  or wait for the Java 8 CI job.
- CI runs common, internal, otel and redis-store on Java 8 only. Server and
  dynamodb-store run 8, 11, 17 and 19; server-ai runs 8, 11 and 17. So common
  and internal are not tested on JDK 17 here, but the server runs them there.
  Gson cannot reflect into JDK classes on JDK 16+, so do not put a JDK type
  such as `java.time.Duration` in a field that Gson reflects.
- Every runtime dependency, including embedded and vendored code, must ship
  Java 8 bytecode (class file major version 52). New releases of libraries
  often drop Java 8, and the failure is an `UnsupportedClassVersionError` at
  load time. Check a class from the jar before you bump or add a dependency:
  `javap -v -cp <jar> <class> | grep major`.

### Android API 21 for common and internal

android-client-sdk uses common and internal at runtime. Its `minSdk` is 21, and
it does not enable core library desugaring. D8 converts Java 8 language
features (lambdas, method references, default and static interface methods in
our own code), so those are safe. D8 does not add library classes or methods
that the device does not have.

- Below API 24: no `java.util.function`, `java.util.stream`, `Optional` or
  `CompletableFuture`. No `Map` default methods (`computeIfAbsent`,
  `getOrDefault`, `putIfAbsent`, `merge`, `compute`, `forEach`), and no
  `Iterable.forEach` or `Collection.stream` / `removeIf`. A lambda or method
  reference whose target type is in `java.util.function` (for example,
  `EventSummarizer::new` passed as a `Function`) also needs the missing type.
- Below API 26: no `java.time`, `java.nio.file` or `java.util.Base64`.
- D8 backports a few static methods, such as `String.join` and the `Objects`
  helpers. A tool may flag them as API 26, but they do not crash. This does not
  extend to types or to interface default methods.
- **Nothing enforces this.** java-core has no Android CI job. The
  `build-android.gradle` files are leftovers that no workflow runs, and
  `lib/shared/internal/CONTRIBUTING.md` still describes an Android CI job that
  no longer exists. The android-client-sdk CI runs its instrumented tests on
  API 25, so it does not catch API 24 gaps. Android lint does not check calls
  inside a library jar. The JVM tests pass in every case.
- **Check the jar yourself** after any change to common or internal. You need
  a JDK for the build. The scan needs only `unzip` and `strings`:

  ```bash
  hits=$(for p in common internal; do
    dir=lib/shared/$p
    "$dir/gradlew" -q jar -p "$dir" >&2 || { echo "build failed: $p"; continue; }
    v=$(sed -n 's/^version=//p' "$dir/gradle.properties")
    d=$(mktemp -d) && unzip -q "$dir/build/libs/launchdarkly-java-sdk-$p-$v.jar" -d "$d"
    find "$d" -name '*.class' | sort | while read -r f; do
      if strings -a "$f" | grep -qE 'java/(time|util/function|util/stream|util/Optional|util/concurrent/CompletableFuture|nio/file)|computeIfAbsent|computeIfPresent|getOrDefault|putIfAbsent|removeIf|replaceAll'; then
        echo "$p: ${f#"$d"/}"
      fi
    done
  done)
  printf '%s\n' "$hits"
  [ "$hits" = "internal: com/launchdarkly/sdk/internal/collections/IterableAsyncQueue.class" ]
  ```

  The last line exits 0 only when that one class is the only hit.
  `IterableAsyncQueue` uses `CompletableFuture`, and only the server uses it.
  Android has its own `LDFutures` instead. Any other line needs a fix, or a
  reason why Android never loads that class.
- Keep common and internal light. Do not add Guava or other large runtime
  dependencies to them, because Android apps pay for the size and can
  conflict with their own versions. Common keeps Gson and Jackson out of its
  published POM on purpose (`privateImplementation` in its `Dependencies.kt`).
- `lib/shared/common/CONTRIBUTING.md` still says common is limited to Java 7.
  It now targets Java 8, with the same Android limits as internal.

## API surface of common and internal

- **Anything that server or Android calls must be `public`.** They use these
  libraries from a jar, in other packages. The library's own tests are in the
  same package, so they compile against package-private members and do not
  catch a missing modifier. Before the upstream release, build the consumer
  against a local copy (see below), or search the consumer for every new
  call.
- **Android implements some internal interfaces.** For example,
  android-client-sdk has its own `EventSummarizerInterface` implementation. A
  new abstract method breaks Android's build, so add a default method that
  delegates to the existing one. Before you change or remove a public member
  of common or internal, search `launchdarkly/android-client-sdk` as well as
  `lib/sdk/server`.
- **Android declares a class inside internal's events package.**
  `SameContextPerContextEventSummarizer` is in
  `com.launchdarkly.sdk.internal.events` in android-client-sdk, and it uses
  package-private members of `EventSummarizer`. In that package,
  package-private members are API for Android too.
- **A behavior change in internal reaches Android at its next bump.** If the
  behavior is for the server only, put it behind an option (for example, a
  field in `EventsConfiguration`) whose default keeps the current behavior,
  and turn it on in the server.
- Common is public API for both SDKs, and semantic versioning applies to it
  from the application's point of view. Internal's versioning is from the
  point of view of SDK code; see its `CONTRIBUTING.md`. Public types added to
  common need the `@since` tag format that `lib/shared/common/CONTRIBUTING.md`
  describes.

## Testing a downstream package against an unreleased change

- Run `gradlew publishToMavenLocal -PskipSigning=true` in the upstream package,
  then build the downstream package. Most builds list `mavenLocal()` before
  Maven Central, so the local copy wins. otel does not use `mavenLocal()`, and
  the server contract-test service checks Maven Central first.
- The local copy takes the version in `gradle.properties`, which is usually a
  version that is already released. It then hides the real release in every
  later local build on that machine. Give the upstream a `-SNAPSHOT` version
  for the test, and point the downstream pin at it.
- A stale local copy can hide an API mismatch until CI or review finds it.
  Publish again after every upstream change. When you finish, delete
  `~/.m2/repository/com/launchdarkly/<artifact>/<version>` and revert both
  version changes.
- Do not push a downstream pin to a version that exists only in your local
  repository. CI resolves from Maven Central.

## Release configuration

- **A new package needs release wiring in many places.** A missed step has
  produced release tags with nothing published to Maven Central. Update all of
  these: `release-please-config.json`, `.release-please-manifest.json`,
  `.github/workflows/release-please.yml` (the job output and a release job),
  a CI workflow in `.github/workflows`, the choice lists in
  `manual-publish.yml` and `manual-publish-docs.yml`, issue templates in
  `.github/ISSUE_TEMPLATE`, the table in `README.md`, and
  `.sdk_metadata.json` for an SDK.
- **A source file that holds a version string** must be in that package's
  `extra-files` in `release-please-config.json`, with
  `x-release-please-start-version` / `x-release-please-end` markers around the
  value. `Version.java` in the server and `AISdkInfo.java` in server-ai are
  the examples.
- **Do not change `package-name` or the tag format of an existing package.**
  Release-please finds the previous release by its tag. A change makes it
  release old changes again. The otel `package-name` of
  `lib/java-server-sdk-otel` looks wrong, but its existing tags use it.
