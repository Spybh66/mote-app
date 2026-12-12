# Mote app CI: how sessions share it

GitHub gives this public repo free Actions minutes but only a few **macOS runners at a time**. Several Claude sessions
work on the app at once, and when each pushed its own branch they queued behind each other for 30+ minutes. So:

| Branch | What CI runs | Who pushes it |
|---|---|---|
| `wip/<topic>` (one per session) | `Build` → **android** job only (Linux): Android build, unit tests incl. libmote's `commonTest`, lint. Compiles all common Kotlin, so most errors show here | the session that owns it |
| `wip/integration` | `Build` (android **and** ios: iOS Kotlin compile) + `libmote iOS tests` (iOS simulator: Opus decoder round trip etc.) | **only the CI coordinator session** |
| `mote/**` | the above + `Mote iOS (unsigned IPA)` (35 min). **Only when the owner approves an IPA build** | the coordinator, on the owner's word |

Every workflow cancels an older run on the same branch when a newer push arrives (`concurrency`).

## For a session working on the app

1. Work on your own `wip/<topic>` branch, in your own git worktree. Push it whenever you like: you get the Linux
   job (≈ 8–15 min).
2. Code in `iosMain`/`iosTest`, or cinterop, is only compiled on `wip/integration`. When your branch is green on
   Linux and you want the iOS check (or are done), message the **CI coordinator** session: branch, commit, and
   whether it is ready to merge or only needs an iOS compile.
3. Never push `wip/integration` or `mote/**` yourself.
4. When the coordinator reports an iOS failure on your commit, fix it on your branch and tell it again.
5. `resampler`'s `testResamplerTiming` is a wall-clock test that sometimes fails on a busy runner; rerun it rather
   than changing it.

## For the coordinator

- Batch: wait until the sessions that are close are ready (or about 20 min after the first request), then merge
  every ready branch into `wip/integration` and push once.
- A merge conflict goes back to the owning sessions, not resolved by guesswork.
- Report per branch: green, or the first errors with file:line, to the session that owns the failing code.
- When the owner approves an IPA: fast-forward a `mote/*` branch to a green `wip/integration` commit and push it.
