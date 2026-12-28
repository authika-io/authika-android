# Authika Android SDK

Kotlin SDK and Jetpack Compose components that sign a user in through the system browser and keep
the session in the Android Keystore. Android 8.0 (API 26) or later.

It works only with the [synthetic Authika issuer](https://github.com/authika-io/authika/blob/main/docs/oidc-demo.md)
on the device's own loopback address. Anyone with local access can obtain a demo identity. Require human
security review before connecting real users.

| Module | Contents |
| --- | --- |
| `core` | Protocol, session and token rotation. Plain Kotlin without Android classes |
| `android` | `SystemBrowser` (Custom Tabs) and `KeystoreVault` (encrypted token storage) |
| `compose` | `AuthikaGate`, `SignInPanel` and `SessionBar` |
| `sample` | App used by the end-to-end tests |

## Use

Create one client per realm and process, for example in your `Application`.

```kotlin
val client = AuthikaClient(Realm.EAST, SystemBrowser(context), KeystoreVault(context, Realm.EAST))
```

```kotlin
AuthikaGate(client) { session ->
    SessionBar(session, onSignOut = { scope.launch { client.signOut() } })
}
```

`AuthikaGate` restores a stored session, shows sign-in and error messages, and checks the session each time
the app returns to the foreground. It only decides what is displayed. Every API must check access itself.
Without Compose, collect `client.state` and call `restore`, `signIn`, `check`, `refresh` and `signOut`.
These functions report failures in their result and do not throw.

`client.tokenFor(url)` returns the access token only for URLs below the realm's issuer. Read it again for every
request and never store it. It is null during a rotation.

Android blocks plain HTTP by default. Allow it for `127.0.0.1` only, as in the sample's
[network configuration](sample/src/main/res/xml/network.xml).

## Behavior

**Sign-in.** Each attempt uses a fresh state, nonce and S256 verifier, kept in memory for at most 60 seconds.
The SDK checks state, issuer and duplicate parameters before the exchange, then the ID token's RS256
signature, issuer, sole audience, nonce, subject and times. It allows 60 seconds of clock skew. Closing the browser
cancels. Concurrent calls share one browser visit.

**Callback.** The redirect URI is `io.authika.demo:/callback`. Any installed app can claim or call a custom
scheme. A forged callback is dropped, and a stolen code is useless without the verifier, but another app can still
receive the redirect and make sign-in fail. Production needs verified HTTPS links, which the demo issuer does not offer.
Older Android versions also write the callback to the system log. Its code is single-use and needs the verifier.

**Rotation.** Concurrent refreshes share one rotation. If the request never left the device, the session is kept. If the
response was lost, the session ends, because sending a spent refresh token again would look like theft.

**Storage.** Only the subject and the refresh token are stored. They are encrypted with AES-256-GCM under a
non-exportable Keystore key, bound to the realm and excluded from backups. Altered data or a lost key means
signed out. If storage is unavailable, sign-in still works, but `SignedIn.remembered` is false. The key does not require
the user to unlock the device again, and a compromised device can use it while the app is installed.

**Sign-out.** Local credentials are erased first, then the grant is revoked. `SIGN_OUT_UNCONFIRMED` means the issuer did not
confirm. After a sign-out during a rotation, the newest token is revoked.

## Test

| Command | Needs |
| --- | --- |
| `gradle -p core test` | JDK 17 or later, no Android SDK |
| `gradle -p core liveTest` | The issuer: `cargo run --locked --example oidc` in `authika-io/authika` |
| `./gradlew lintDebug :sample:assembleRelease` | Android SDK |
| `ci/device-tests.sh PATH/TO/oidc` | One emulator with Chrome, and port 8081 free |

The device tests use the real browser and the live issuer. CI runs them on API levels 28 and 36.
They have not run on physical devices or with browsers other than Chrome. The shrunk release build is only compiled.
