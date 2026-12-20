# numen.link: the Numen link on the head unit

The head unit's side of the Numen iPhone link. The contract is `docs/protocol.md`; `docs/test-vectors.json` holds fixed
inputs and the outputs of this code, for the iOS side to check against.

| Path | What it is |
|------|------------|
| `native/src/numen/` | The daemon (Java 7): `Daemon` (loop, `run` / `methods`), `Link` (handshake and session), `Wire` (framing, session frames), `Crypto` (HKDF, MACs), `Json`, `Base64`, `Store` (`/data/nemesis/numen`), `Hub` (shared state, pairing, auth guard), `Car` (reflection reads), `Cond` (EV Routing's `epp.precondition` socket), `Discovery` (ARP), `Ctl` and `CtlSocket` (`numen.ctl`) |
| `native/test/numen/` | `Tests` (desktop JVM: primitives, RFC vectors, framing, pairing and reconnect against a fake phone, lockout, store, control) and `Vectors` (writes `docs/test-vectors.json`) |
| `native/build.sh` | Builds `bin/numen.jar` (dex, API 19) with javac `--release 7` and d8 |
| `native/test.sh` | Runs the tests on this machine and rewrites `docs/test-vectors.json` |
| `svc/numen.sh` | The service: `app_process /system/bin numen.Daemon run` (same pattern as wireless.projection's `nemap.jar`) |
| `scripts/post.sh` | Creates `/data/nemesis/numen` (mode 700) |

Requires `projection.ev-routing` (the `epp.precondition` socket, its REQ/REL/STATE lines). The daemon sends no other car write.

Car reads known so far: READY (`IHEVService.getHEVStatus(44)`), the owner's conditioning setting (`getHEVStatus(94)`) and the
conditioning indicator (`IBCMService.getBattCondIndSta()`). Everything else is null in the status and out of `caps` until its call
is found: `numen.Daemon methods` prints the methods of both stubs on the car.
