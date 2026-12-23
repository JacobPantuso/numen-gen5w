# numen.link: development notes

The head unit's side of the Numen iPhone link. The contract is `docs/protocol.md`; `docs/test-vectors.json` holds fixed
inputs and the outputs of this code, for the iOS side to check against.

| Path | What it is |
|------|------------|
| `native/src/numen/` | The daemon (Java 7): `Daemon` (loop, `run` / `methods`), `Link` (handshake and session), `Wire` (framing, session frames), `Crypto` (HKDF, MACs), `Json`, `Base64`, `Store` (`/data/nemesis/numen`), `Hub` (shared state, pairing, auth guard), `Car` (reflection reads), `Cond` / `Warm` (battery warming: the car calls, leases), `Discovery` (ARP), `Ctl` and `CtlSocket` (`numen.ctl`) |
| `native/test/numen/` | `Tests` (desktop JVM: primitives, RFC vectors, framing, pairing and reconnect against a fake phone, lockout, store, control) and `Vectors` (writes `docs/test-vectors.json`) |
| `native/src/numen/Log.java` | The log: one line per event to logcat (tag `Numen`) and `/data/nemesis/numen/numen.log`, rotated to `numen.log.1` at 512 KB |
| `native/build.sh` | Builds `bin/numen.jar` (dex, API 19) with javac `--release 7` and d8 |
| `native/test.sh` | Runs the tests on this machine and rewrites `docs/test-vectors.json` |
| `svc/numen.sh` | The service (toolbox only): `CLASSPATH=bin/numen.jar app_process /system/bin numen.Daemon run` |
| `scripts/post.sh` | Creates `/data/nemesis/numen` (mode 700) |
| `app/` | The Numen screen (Android, API 19, Java 7 level): `app/build.sh`, sources, `app/build/` (not committed) |

## The daemon

- One link thread per phone address in the ARP table (at most four), so a connected phone doesn't block pairing another.
- The phone is dropped after 15 s without a frame from it; its conditioning requests are released.
- Head unit shutdown (SIGTERM or the shutdown hook) sends `shutdown` with `head_unit_off`.
- A corrupt `phones.json` or `car.json` is moved aside (`.bad`) and logged; the daemon goes on.
- Condition ids are per phone: the car sees `<4 bytes of phoneId>.<id>`. A charger request's lease never outlives the phone's.

## numen.ctl (the screen's commands, one per connection)

`PAIR_OPEN` (the QR payload, or `ERR full|paused`), `PAIR_CANCEL`, `PHONES` (JSON, with `connected`), `REMOVE <id>`,
`STATE` (pairing, counts), `COND` (the warming STATE line), `CAR` (`CAR <name>`), `FEATURES` (JSON: when the warming state last changed, and
when battery level, charging and doors and trunk last went to a phone and whether the car had a value), `WALKAWAY [on|off]`
(`WALKAWAY on=0|1 state=<word> lastLock=<ms> line=<dBm> signal=<dBm>|- wired=0|1`, also `WALKAWAY line <dBm>`; see Walk-away lock below), `LOG [n]` (the last n
lines, default 200, at most 500).

## Walk-away lock

Off by default; the Walk-Away Lock row on the Features card turns it on (kept in `/data/nemesis/numen/walkaway`). It arms
when the car leaves READY, and locks the car (BCMManager.lockDoor) once a door has been opened and shut since, every door
and the tailgate are shut, the car reads unlocked, and the phone walked away, by its Wi-Fi signal at the head unit's
access point (bin/numen-rssi, from native/rssi: Broadcom's per-station RSSI, read after a ping so it is fresh). Smoothed
(median of 3, 0.6 moving average), the signal at or below the line (`WALKAWAY line <dBm>`, default -70) for 3 s, or 6 dB
past it for 1 s, locks. A phone that goes silent locks only if its signal was already within 10 dB of the line and had fallen 8 dB or more since the door shut; one that
vanishes while strong (the access point or its Wi-Fi went down) never does. Every clock starts at the last door shutting at
the earliest. Unlocking re-arms it. A daemon that starts with the car already off doesn't arm. Logged under `walkaway`.

## Dog Mode

ccNC runs it; this package only reports it (native/src/numen/DogMode.java). ccNC writes `/data/ccnc/dogmode.json` when the
owner taps Start: `{"v":1,"state":"off"|"armed","setTempC":21.0,"id":"<new per run>","at":<elapsedRealtime ms>,"boot":"<boot_id>"}`,
to a temporary file and renamed. It is read every 0.5 s. While armed, walk-away lock stands down (state `dog_mode`). Logged
under `dogmode`.

## First setup logs

The first lines after the service starts are the setup report: package, model, CAN, uid, the `ro.build.product*` properties,
whether `wlan0` exists, the wlan0 ARP addresses (no hardware addresses), the warming state, and every car read with its raw
value or its exception. Then discovery, connect results, hello, auth results (with the reason), pairing opened, closed, expired
and failed, phones stored, replaced and removed (name and six characters of the id), every condition request and its
reply, every warming start, stop and car refusal (tag `warm`), and a status summary each minute. Keys, MACs, nonces and the QR payload are never logged.

## The Numen screen

`app/` builds `Numen.apk` (`app/build.sh`; the car build targets API 19, with no shared uid). `numen.ctl` accepts root, system,
and the app's own uid, found by package name in `/data/system/packages.list`. `TARGET_SDK=30 DEBUGGABLE=1 app/build.sh` makes
`Numen-emulator.apk` for the emulator: debuggable, never shipped. The screen shows fake data with the intent extra `preview=home|home-off|home-empty|remove-confirm|pair|paired|error-full|error-paused|log|welcome`.
The home screen lists the phones and Features: Preconditioning, Battery Level, Charging Status and Doors and Trunk, each with
its state and when it was last updated, and Walk-Away Lock, whose pill turns it on and off.
Copy `app/build/Numen.apk` to `app/Numen.apk` before packaging (NEMESIS.data's `[app.1]`). Screenshots: `screenshots/android/`.

## Not done

- Pack temperature and gear are not read by the daemon yet (no car call is known): the status sends them as null and the screen
  leaves the pack line out.
- Nothing is verified on the car: the setup report, the numen.ctl access from the app (its uid via packages.list), and the car's READY flag
  lookup are unconfirmed until the first install.

Needs no other package. Battery warming is `Warm`: the car's own navigation calls on the HEV service, by reflection from the
daemon (root). It starts only while the car's indicator is off and stops only what it started (EV Routing 1.3.2 also starts only while it is
off), so EV Routing and the car's navigation keep their own warming. Gap, both ways: a start in its first 2 min (indicator not
on yet) looks idle, so both may start and the first to stop ends it for both; each starts again on its next check.
The daemon sends no other car write.

Car reads known so far: READY (`IHEVService.getHEVStatus(44)`), the owner's conditioning setting (`getHEVStatus(94)`) and the
conditioning indicator (`IBCMService.getBattCondIndSta()`). Everything else is null in the status and out of `caps` until its call
is found: `numen.Daemon methods` prints the methods of both stubs on the car.
