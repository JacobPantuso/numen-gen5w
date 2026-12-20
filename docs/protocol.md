# Numen link protocol, version 1

The one contract between the Numen iOS app and the Numen Nemesis package on a Gen5W head unit.
Both sides implement exactly this. Change it only by bumping `v`.

## Transport

- Numen (iPhone) listens with `NWListener` on **TCP 47620** while its CarPlay scene is connected and while its
  pairing screen is open. iOS asks no Local Network permission for incoming connections.
- The package daemon connects **out** to the phone. It finds the phone's IPv4 address in `/proc/net/arp` (entries on
  `wlan0`), falling back to dnsmasq's lease file, and retries every 3 s while an address is present. The car opens no
  listening port on the network.
- One connection at a time per phone. Either side may close; the daemon reconnects.

## Framing

Every frame: `u32 big-endian length N`, then `N` bytes of body.

- **Handshake frames** (before `auth_ok`): body = UTF-8 JSON object.
- **Session frames** (after `auth_ok`): body = `u64 BE counter` ‖ `UTF-8 JSON` ‖ `32-byte tag`,
  `tag = HMAC-SHA256(S, dir ‖ counter ‖ json)`, `dir` = one byte, `0x01` head unit → phone, `0x02` phone → head unit.
  Each direction's counter starts at 1 and must strictly increase; a frame with a bad tag or a counter that isn't
  higher than the last accepted one closes the connection.
- Max body 64 KiB. Base64 below is standard with padding; `b64url` is URL-safe without padding.

## Keys

- `HKDF` = HKDF-SHA256 (RFC 5869). `HMAC` = HMAC-SHA256. All keys 32 bytes.
- `carId`: 16 random bytes the package generates once and keeps. `phoneId`: 16 random bytes Numen generates once per
  car pairing (a reinstall makes a new one).
- Pairing secret `s`: 32 random bytes, in the QR code. Long-term key `L`: per phone, from pairing.
- Session key: `S = HKDF(ikm = K, salt = nc ‖ np, info = "numen-session-v1", 32)` where `K` = `s` while pairing, `L` after.

## QR code (pairing)

Shown on the head unit by Nemesis › Numen › Pair New Phone, only in Park, valid **120 s, single use**:

`numen://pair?v=1&car=<b64url carId>&p=<b64url 8-byte pairId>&s=<b64url s>&name=<percent-encoded car name>`

Numen scans it, starts listening and waits for the daemon (which retries every 3 s while pairing is open).

## Handshake

1. Head unit → phone, `hello`:
   `{"t":"hello","v":1,"car":"<b64 carId>","phone":"<b64 phoneId>"|null,"pair":"<b64 pairId>"|null,"nc":"<b64 16 bytes>","pkg":"1.0.0","model":"CEEV","can":"250818","name":"IONIQ 6","caps":["soc","packTemp","range","charging","body","occupancy","condition"]}`
   While pairing is open the daemon sends `pair` and `phone: null`; otherwise `phone` = a stored phone it is trying.
   `caps` lists only what this car can read right now.
2. Phone → head unit, `auth`:
   `{"t":"auth","np":"<b64 16 bytes>","phone":"<b64 phoneId>","name":"Jacob's iPhone","mac":"<b64 HMAC(K, "numen-auth-p" ‖ nc ‖ np)>"}`
   The phone answers a `hello` only if `car` (and `pair`, when pairing) match what it holds.
3. Head unit → phone: `{"t":"auth_ok","mac":"<b64 HMAC(K, "numen-auth-c" ‖ nc ‖ np)>"}`,
   or `{"t":"error","code":"unknown_phone"|"pair_expired"|"pair_paused"|"full"|"not_park"|"version"}` and close.
4. **Pairing only**, after `auth_ok`: both compute
   `L = HKDF(ikm = s, salt = nc ‖ np, info = "numen-link-v1 " ‖ carId ‖ phoneId, 32)` (carId and phoneId raw bytes).
   Nothing is stored before this point. The head unit stores `{phoneId, name, L}` (a phone with the same phoneId is
   replaced; at most 4 phones), ends pairing, and the session continues with `K = s` until the next connection.
   Its first session frame is `{"t":"paired","car":"<b64 carId>","name":"IONIQ 6"}`. Numen stores `L` in the Keychain
   (after first unlock, this device only), keyed by carId.

Failed `auth`: 5 within 10 minutes pauses pairing for 10 minutes (`pair_paused`).

## Session messages (JSON inside session frames)

Phone → head unit:
- `{"t":"subscribe","fields":["soc","packTemp","range","charging","body","occupancy","condition"],"minIntervalMs":1000}`
- `{"t":"condition","id":"<uuid>","mode":"now"|"charger","etaSec":1200,"distanceM":38000,"leaseSec":600}`
  (`charger`: the package counts `etaSec` down itself; renew by sending the same id again)
- `{"t":"condition_stop","id":"<uuid>"}`
- `{"t":"unpair"}` → the head unit forgets this phone and closes.
- `{"t":"ping"}`

Head unit → phone:
- `{"t":"status", ...}`: the first after `subscribe` is full; later ones carry only top-level keys that changed.
  A value the car can't read is `null`. Fields:
  - `ready` bool, `gear` "P"|"R"|"N"|"D"|null
  - `soc` number %, `rangeKm` number, `packTempMinC` / `packTempMaxC` number
  - `charging`: `{"plugged":bool,"plug":"ac"|"dc"|null,"active":bool,"powerKw":number,"minToFull":int,"limitAc":int,"limitDc":int}`
  - `body`: `{"doors":[fl,fr,rl,rr],"trunk":bool,"hood":bool,"locked":bool}`
  - `occupancy`: `{"driverBelt":bool,"passengerSeat":bool,"rearSeats":bool}`
  - `condition`: `{"state":"off"|"waiting"|"requested"|"active"|"timed_out"|"ended","source":"apple_maps"|"android_auto"|"numen"|null,"leaseEndsSec":int|null}`
- `{"t":"pong"}`
- `{"t":"shutdown","reason":"ignition_off"}`: sent right after a final full `status` when the car leaves Ready or
  the head unit starts shutting down.
- `{"t":"error","code":"...","id":"<request id>"|null}`: e.g. `condition_unavailable` (EV Routing absent or CarPlay down),
  `not_ready`, `setting_off`, `rate_limited`.

Heartbeat: the head unit sends something (`status` or `pong`) at least every **5 s**. Numen treats **15 s** of silence
as the head unit gone and falls back to its adapters.

## What the link never does

No unlock, no raw CAN, no shell, no installs. The only car write is a conditioning request, and only through
EV Routing's `Precondition`, which stays the single owner of the car's conditioning calls.
