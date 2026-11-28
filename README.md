# iroh-kmp

Kotlin Multiplatform bindings for [iroh](https://github.com/n0-computer/iroh).
This project owns the Rust bridge and Kotlin API. Applications get coroutine-based
QUIC connections and bidirectional streams through one Maven dependency. The
upstream Rust transport handles peer authentication, hole punching, relay fallback
and selection of a direct path when one becomes available.

| Kotlin target | Delivered binaries |
| --- | --- |
| macOS | `macosArm64`, `macosX64` (macOS 11+) |
| iOS | `iosArm64`, `iosSimulatorArm64`, `iosX64` (iOS 14+) |
| JVM | macOS arm64/x64, Linux x64 (glibc), Windows x64, JDK 11+ |
| Windows Native | `mingwX64` |
| Linux Native | `linuxX64` |
| Android | API 26+, `arm64-v8a`, `armeabi-v7a`, `x86`, `x86_64` |

## Use from Kotlin

Add `mavenCentral()` and the dependency to `commonMain`. Replace `VERSION` with a
[published version](https://central.sonatype.com/artifact/moe.tlaster/iroh-kmp).
The first publication is triggered by a release tag.

```kotlin
commonMain.dependencies {
    implementation("moe.tlaster:iroh-kmp:VERSION")
}
```

On Android, call `IrohAndroid.initialize(applicationContext)` from
`Application.onCreate()` before creating endpoints. The AAR contributes the
Internet and network-state permissions, native binaries and consumer keep rules.

```kotlin
import moe.tlaster.iroh.*

val alpn = "my-app/1".encodeToByteArray()
val endpoint = IrohEndpoint.bind(
    alpn = alpn,
    secretKey = deviceSeed, // 32 secret bytes, persisted by the application
    relayUrls = listOf("https://relay.example.org"),
)
try {
    val localAddress = endpoint.currentAddress() // Send through the application's pairing channel.
    val connection = endpoint.dial(pairedPeer)    // IrohAddress with the peer's pinned public ID.
    try {
        val stream = connection.openBi()
        stream.writeAll("hello".encodeToByteArray())
        stream.finishWrite()
        while (true) {
            val bytes = stream.read(16 * 1024) ?: break
            consume(bytes)
        }
    } finally {
        connection.close()
    }
} finally {
    endpoint.shutdown()
}
```

The accepting endpoint calls `accept()` and checks the authenticated
`connection.peerId` against its own authorized devices before serving streams
with `acceptBi()`. The peer sees a newly opened stream after its first write or FIN.
`finishWrite()` half-closes the sending direction. `cancel()` aborts both directions.
A coroutine cancelled during a write can leave a prefix delivered.

An empty relay list selects direct-only mode. Configure the same trusted HTTPS
relay on both devices for restrictive NATs. An endpoint only accepts peer-provided
relay URLs from its own configured list. Exchange the paired ID and address hints
over an authenticated channel. The library uses iroh's minimal preset. It does
not register a public device directory. An address is a snapshot and the relay may
register after binding. Collect `connection.selectedPath` for `DIRECT`, `RELAY`,
or a temporarily unknown path (`null`).

## Develop and verify

The wrapper pins Kotlin 2.3.20, Rust 1.96.0 and iroh 1.5.0. Cargo.lock pins the
transitive Rust dependencies. The bridge enables the ring TLS provider and leaves
iroh's optional private Apple datapath disabled.

Install JDK 21, Python 3.9+, Rust via rustup, and the SDK/toolchain for the target.
Apple builds need Xcode. Windows Native uses MinGW-w64 GCC and
`rustup target add x86_64-pc-windows-gnu`. Android builds use NDK
`28.2.13676358`, SDK 35, and the four Android Rust targets listed in the CI matrix.

```sh
cargo test --locked --manifest-path native/Cargo.toml
./gradlew -PreleaseVersion=0.0.0-local publishKotlinMultiplatformPublicationToStageRepository publishJvmPublicationToStageRepository
./gradlew -p verification -PreleaseVersion=0.0.0-local jvmTest
```

Gradle builds the Rust libraries it needs. Local JVM builds include the host
binary. CI builds the release JVM JAR with all four desktop binaries. Kotlin/Native
consumers receive the static Rust archive inside their cinterop KLIB. Applications
consume the published artifacts without installing Rust.

When redistributing the native binaries, include the third-party notices. The JVM
JAR contains `META-INF/iroh-kmp/THIRD-PARTY-NOTICES.txt` and the AAR contains
`assets/iroh-kmp/THIRD-PARTY-NOTICES.txt`. Kotlin/Native embeds the same text in the static
archive inside its cinterop KLIB. Every Maven coordinate also publishes a
`notices` classifier JAR with an extractable copy.
Regenerate the notices with `python3 tools/generate-notices.py` after changing
the locked dependencies, Rust toolchain, or target list.

When changing the Rust FFI, regenerate and commit `bindings/`. Gobley is the
generic UniFFI code generator. All iroh-specific bridge code lives in `native/`.
CI regenerates bindings and checks for drift.

```sh
cargo install --locked --git https://github.com/gobley/gobley --tag v0.3.7 gobley-uniffi-bindgen
python3 tools/generate-bindings.py
```

To exercise relay transport and the transition to direct on one machine, start
the upstream iroh-relay server and run the Rust suite with
`IROH_KMP_TEST_RELAY=http://127.0.0.1:PORT/` and `-- --include-ignored`.

## Publish

The build workflow stages the Maven variants on macOS, Windows and Linux, runs
the independent consumer (including Android instrumentation), and verifies every
referenced variant and native archive. Ordinary builds sign a test bundle with
a temporary key. A push of a version tag such as `v0.1.0` signs the verified files
and submits a single release bundle to the
[Sonatype Central Portal](https://central.sonatype.org/publish/publish-portal-api/).

| GitHub Actions secret | Value |
| --- | --- |
| `OSSRH_USERNAME`, `OSSRH_PASSWORD` | Central Portal user-token username and password for the `moe.tlaster` namespace |
| `SIGNING_KEY` | Base64 of an exported OpenPGP secret signing key (binary or ASCII armor) |
| `SIGNING_KEY_ID` | Signing key ID or fingerprint |
| `SIGNING_PASSWORD` | OpenPGP key passphrase |

If Central has accepted an upload and is still processing it, run
**Resume Central deployment status** using the deployment UUID from the job log.
The workflow polls that upload through publication.
