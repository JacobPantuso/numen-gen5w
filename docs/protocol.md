# Numen link protocol, version 1 (rev 2, 2026-12-20)

The one contract between the Numen iOS app and the Numen Nemesis package on a Gen5W head unit.
Both sides implement exactly this. Change it only by bumping `v`.

## Transport

- Numen (iPhone) listens with `NWListener` on **TCP 47620** while its CarPlay scene is connected and while its
  pairing screen is open. iOS asks no Local Network permission for incoming connections.
- The package daemon connects **out** to the phone. It finds the phone's IPv4 address in `/proc/net/arp` (entries on
  `wlan0`), falling back to dnsmasq's lease file, or, with wired CarPlay (1.8.1 and
  later), the phone's IPv6 link-local address on `ncm0`, which is used before Wi-Fi, and retries every 3 s while an address is present. The car opens no
  listening port on the network.
- One connection at a time per phone. Either side may close; the daemon reconnects.

## Framing

Every frame: `u32 big-endian length N`, then `N` bytes of body.

- **Handshake frames** (before `auth_ok`): body = UTF-8 JSON object.
- **Session frames** (after `auth_ok`): body = `u64 BE counter` ‖ `UTF-8 JSON` ‖ `32-byte tag`,
  `tag = HMAC-SHA256(S, dir ‖ counter ‖ json)`, `dir` = one byte, `0x01` head unit → phone, `0x02` phone → head unit.
  Each direction's counter starts at 1 and must strictly increase; a frame with a bad tag or a counter that isn't
  higher than the last accepted one closes the connection.
- Max body 64 KiB; JSON nesting deeper than 16 is rejected. Base64 below is standard with padding; `b64url` is URL-safe without padding.

## Keys

- `HKDF` = HKDF-SHA256 (RFC 5869). `HMAC` = HMAC-SHA256. All keys 32 bytes.
- `carId`: 16 random bytes the package generates once and keeps. `phoneId`: 16 random bytes Numen generates once per
  car pairing (a reinstall makes a new one).
- Pairing secret `s`: 32 random bytes, in the QR code. Long-term key `L`: per phone, from pairing.
- Session key: `S = HKDF(ikm = K, salt = nc ‖ np, info = "numen-session-v1", 32)` where `K` = `s` while pairing, `L` after.

## QR code (pairing)

Shown on the head unit by Nemesis › Numen › Pair New Phone, in any gear, valid **120 s, single use**:

`numen://pair?v=1&car=<b64url carId>&p=<b64url 8-byte pairId>&s=<b64url s>&name=<percent-encoded car name>`

Numen scans it, starts listening and waits for the daemon (which retries every 3 s while pairing is open).

## Handshake

1. Head unit → phone, `hello`:
   `{"t":"hello","v":1,"car":"<b64 carId>","pair":"<b64 pairId>"|null,"nc":"<b64 16 bytes>","pkg":"1.9.1","model":"CEEV","can":"250818","name":"IONIQ 6","powertrain":"ev","caps":["soc","packTemp","range","charging","body","occupancy","condition","energy","trip","whileOff","dogMode"]}`
   `pair` is set only while pairing is open. `caps` lists only what this car can read right now.
   `pkg` is the package version, `model` and `can` the model code and firmware date from the unit's firmware name, `name`
   the car's name from that model code (`"Your car"` for a code the package doesn't know).
   `powertrain` (1.8.1 and later) is `"ev"` or `"phev"` by which of the car's own apps its firmware has, null when that
   doesn't tell (a hybrid, or a firmware not seen yet).
2. Phone → head unit, `auth`:
   `{"t":"auth","np":"<b64 16 bytes>","phone":"<b64 phoneId>","name":"Jacob's iPhone","mac":"<b64 HMAC(K, "numen-auth-p" ‖ nc ‖ np)>"}`
   Which key `K` the phone uses, in this order:
   1. It has just scanned a code and `pair` equals that code's pairId → `s`, with its existing `phoneId` if it has one
      for this car (re-pairing), else a new one.
   2. Otherwise, it holds `L` for this `car` → `L` (a paired phone reconnects normally, also while pairing is open).
   3. Otherwise it closes without answering.
   The head unit looks the phone up by `phone`: a stored phone → checks `L`, and while pairing is open also `s` (a match
   on `s` re-pairs and replaces that entry); an unknown phone while pairing is open → `s`; else `unknown_phone`.
3. Head unit → phone: `{"t":"auth_ok","mac":"<b64 HMAC(K, "numen-auth-c" ‖ nc ‖ np)>"}`,
   or `{"t":"error","code":"unknown_phone"|"pair_expired"|"pair_paused"|"full"|"version"}` and close.
   (`not_park` was dropped in 1.8.1: pairing works in any gear.)
4. **Pairing only**, after `auth_ok`: both compute
   `L = HKDF(ikm = s, salt = nc ‖ np, info = "numen-link-v1 " ‖ carId ‖ phoneId, 32)` (carId and phoneId raw bytes).
   Nothing is stored before this point. The head unit stores `{phoneId, name, L}` (a phone with the same phoneId is
   replaced; at most 4 phones), ends pairing, and the session continues with `K = s` until the next connection.
   Its first session frame is `{"t":"paired","car":"<b64 carId>","name":"IONIQ 6"}`. Numen stores `L` in the Keychain
   (after first unlock, this device only), keyed by carId, when the `paired` frame arrives (not at `auth_ok`).

Failed `auth`: 5 within 10 minutes pauses pairing for 10 minutes (`pair_paused`).

## Session messages (JSON inside session frames)

Phone → head unit:
- `{"t":"subscribe","fields":["soc","packTemp","range","charging","body","occupancy","condition"],"minIntervalMs":1000,"whileOff":true}`
  `whileOff` (cap `whileOff`, numen.link 1.9.1 and later; left out = false): this Numen keeps its link while the car isn't
  in Ready. See "Outside Ready". An older head unit ignores it and sends `ignition_off`.
- `{"t":"condition","id":"<uuid>","mode":"now"|"charger","etaSec":1200,"distanceM":38000,"leaseSec":600}`
  `leaseSec` ≤ 1800, `etaSec` ≤ 14400. The request ends when its lease ends, whatever the ETA; renew by sending the same
  id again. `charger`: the package counts `etaSec` down itself. Sending a new id replaces the phone's previous request
  without stopping conditioning in between. After the car ends or times out a request, that id is not started again;
  the phone must send a new id.
  `distanceM` may be omitted; `etaSec` may be omitted for `now` only (`charger` without it → `bad_request`). Defaults (to be checked on the car): `now` → time = lease minutes,
  distance = that many km (about 60 km/h); `charger` without `distanceM` → distance = ETA minutes in km.
- `{"t":"condition_stop","id":"<uuid>"}`
- `{"t":"unpair"}` → the head unit forgets this phone and closes.
- `{"t":"ping"}`: at least every **5 s**. The head unit closes the link after **15 s** with no frame from the phone
  (and releases that phone's conditioning requests).

Head unit → phone:
- `{"t":"status", ...}`: the first after `subscribe` is full; later ones carry only top-level keys that changed.
  A value the car can't read is `null`. `ready` and `gear` are always included, subscribed or not; other fields only
  when subscribed. Fields:
  - `ready` bool, `gear` "P"|"R"|"N"|"D"|null (Gen5W: "P", "N" or null; R and D aren't told apart there)
  - `soc` number %, `rangeKm` number, `packTempMinC` / `packTempMaxC` number (Gen5W: the lowest cell only, max null)
  - `charging`: `{"plugged":bool,"plug":"ac"|"dc"|null,"active":bool,"powerKw":number,"minToFull":int,"limitAc":int,"limitDc":int}`
    (Gen5W: `plugged` and `plug` only while charging, null otherwise; `powerKw` null)
  - `energy`: `{"odometerKm":39592.8,"packEnergyWh":37388,"capacityWh":77400}` (numen.link 1.7.0 and later). Odometer in
    0.1 km steps (converted on a miles car); packEnergyWh is the pack's remaining energy (HEV ENERGYMAP_1000MS, 2 Wh a
    step), not yet checked across a drive; capacityWh the pack's capacity as the car reports it (77400 on the 77.4 kWh IONIQ 6, so the rated size, not the usable one). Each null when unread.
  - `trip`: `{"driveWh":int,"climateWh":int,"electronicsWh":int,"batteryCareWh":int,"regenWh":int}` (numen.link 1.7.0
    and later): the car's per-trip energy sums, scaled as the stock EV app does on CAN DB generation 2+ (ccNC EV
    EvData.energy()). driveWh is net of regen and can be negative. When they reset (READY, end of drive, trip reset) is
    not yet confirmed. Each null when unread.
  - `body`: `{"doors":[fl,fr,rl,rr],"trunk":bool,"hood":bool,"locked":bool,"windows":[fl,fr,rl,rr],"sunroof":bool,"driverSide":"left"|"right","walkAwayLock":bool}`
    `doors` and `windows` are by position. `driverSide` says which front is the driver's, so the phone can label
    them Driver and Passenger (numen.link 1.6.0 and later; older head units leave it out: assume `left`).
    `walkAwayLock` (true|false, numen.link 1.6.1 and later; missing = false): the head unit's own walk-away lock setting,
    read-only, re-sent at once when it changes. While it is true, Numen keeps its own walk-away lock off.
    Always false on a wired link (1.8.1 and later): the head unit's lock goes by the phone's Wi-Fi signal.
    (each entry true open, false closed, null unknown; `windows` and `sunroof` were added in numen.link 1.5.0, so an
    older head unit leaves them out)
    A door, lock or window change is sent at once, not held to `minIntervalMs` (numen.link 1.5.1 and later).
  - `dogMode`: `{"state":"off"|"armed","setTempC":21.0|null,"id":"<id per run>"|null}` (cap `dogMode`, numen.link 1.9.0 and
    later). ccNC's Dog Mode, read-only, from the file ccNC writes (native/src/numen/DogMode.java). null: ccNC has written
    nothing (it may not have Dog Mode). `armed`: the owner tapped Start, sent at once while the car is still on (without
    `whileOff` the link closes when it leaves Ready); it does not say that the climate runs. `setTempC` and `id` are null when off.
    `off`: cancelled, over, or the car was switched off and is back in Ready. Only `off` ends a run; it is heard at
    once on an open link, else on the next connection. The same `id` can come again for the same run; a new run has a new one.
    The head unit's walk-away lock stands down while armed; `body.walkAwayLock` keeps saying the owner's setting.
  - `occupancy`: `{"driverBelt":bool,"passengerSeat":bool,"rearSeats":bool}`
  - `condition`: `{"state":"off"|"waiting"|"requested"|"active"|"timed_out"|"ended","source":"apple_maps"|"android_auto"|"numen"|null,"leaseEndsSec":int|null}`
- `{"t":"pong"}`
- `{"t":"shutdown","reason":"ignition_off"|"head_unit_off"}`: sent right after a final full `status` when the car
  leaves Ready (`ignition_off`, only to a phone without `whileOff`) or the head unit starts shutting down. `head_unit_off` is best effort (the unit may power off first);
  the phone must not rely on it. When the car leaves Ready the head unit releases all of that phone's requests.
- Rate limit: at most 6 `condition` / `condition_stop` per phone per minute; more → `rate_limited`.
- `{"t":"error","code":"...","id":"<request id>"|null}`: `condition_unavailable` (the head unit couldn't take the request, e.g. while it shuts down),
  `not_ready`, `setting_off`, `rate_limited`, `bad_request` (unknown or malformed message), `store_failed`.
  Condition ids are per phone: a phone can only stop its own requests.

Heartbeat: the head unit sends something (`status` or `pong`) at least every **5 s**. Numen treats **15 s** of silence
as the head unit gone and falls back to its adapters.

## Outside Ready

With `whileOff` in its last `subscribe` (numen.link 1.9.1 and later; the head unit remembers it per phone, also over a restart):
- The head unit connects whenever it is on and CarPlay is up, whatever Ready reads.
- When the car leaves Ready it releases the phone's conditioning, sends a full `status` with `ready` false at once (not held
  to `minIntervalMs`), and the link stays open. No `shutdown` is sent: `ready` going to false is the car being switched off.
- Status goes on as before. A group the car stops reading goes `null`. `condition` is answered `not_ready`.
- `shutdown` comes only as `head_unit_off`, best effort; the link also just ends when CarPlay does.

Without `whileOff`: connected only in Ready (or while pairing is open, or while the car can't be read yet), and leaving Ready sends `ignition_off` and closes.
With phones of both kinds stored, one without it may be connected once outside Ready and closed right after its `subscribe`.
The first connection with a Numen that has `whileOff` is made in Ready or by pairing; from then on Ready isn't needed.

## What the link never does

No unlock, no raw CAN, no shell, no installs. The only car writes are the battery-warming calls the car's own
navigation makes (route distance, time, station event), made by the daemon itself. It starts only while the car isn't
already warming, and stops only what it started. While another source (the car's navigation, EV Routing) is warming,
the request waits and `condition.state` is `active` with `source` null.
