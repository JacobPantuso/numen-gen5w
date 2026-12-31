# Numen Gen5W

A NEMESIS package that links your Hyundai, Kia or Genesis Gen5W head unit to the **Numen** iPhone app. With it, Numen
gets your car's live state straight from the head unit while you drive with CarPlay, with no OBD adapter needed, and can
ask the car to warm its battery before a fast charger.

![The Numen screen on the head unit](docs/head-unit.png)

## What it does

When your iPhone is connected over CarPlay, the head unit sends Numen:

| | |
|---|---|
| **Battery** | Battery level, range, and the lowest cell temperature |
| **Charging** | AC or DC, minutes to full, and the charge limits |
| **Doors** | Each door, the trunk, the hood, the lock, the windows and the sunroof, the moment they change |
| **Energy** | Odometer, energy left in the pack, and this trip's energy: driving, climate, electronics, battery care and regen |
| **Preconditioning** | Numen can ask the car to warm the battery on the way to a charger, and sees whether it is warming |

It also adds **Walk-Away Lock** (off until you turn it on): after you switch the car off and get out, the head unit
locks the doors once your phone walks away. It works with wireless CarPlay only.

The head unit's **Numen** app (on the home screen and in NEMESIS) shows your paired phones, what Numen is using right
now, and the Walk-Away Lock switch.

## Requirements

- A Gen5W head unit running NEMESIS. Built and tested on an IONIQ 6 (CEEV CAN firmware); other Gen5W EVs should work,
  and the readings a car doesn't have simply stay empty.
- The Numen app on your iPhone, connected to the car with CarPlay, wireless or wired.

## Install

Easiest: open **NEMESIS Manager › Package Store** on the head unit and install **Numen**.

From a USB stick:

1. Download **`numen.link-1.9.2-USB.zip`** from [Releases](../../releases).
2. Extract it onto the root of an empty FAT32 or exFAT stick. You should see `NEMESIS.data` and `numen.link-1.9.2.zip`,
   not inside a folder. Don't extract the second zip.
3. Plug the stick in with the head unit on, and choose **Yes** when NEMESIS asks to install.

Seeing "Invalid package descriptor"? `numen.link-1.9.2.zip` itself was extracted onto the stick. Wipe the stick and use
the USB zip instead.

### HMG-API (beta)

For head units on HMG-API 2.0.0-beta.1 or later. HMG-API 2.0 can't be installed alongside NEMESIS, so use this or the
NEMESIS package, not both.

1. Download **`numen-link-1.9.2-beta.1.zip`** from [Releases](../../releases). Don't extract it.
2. Put it in a folder named `HMGAPI/updates` on a USB stick, and plug the stick in.
3. On the head unit, open **HMG-API › Get mods › Check the USB stick** and tap **Numen**. HMG-API warns that the author
   isn't on its trusted list yet.
4. Tap **Apply changes**, and allow **conditioning** for Numen. Without it Numen can't precondition the battery.
5. Pair your iPhone as below, even if it was paired under NEMESIS.

The Numen tile in the app menu needs HMG-API to know your car's software version (its Supported cars page).

Preconditioning follows HMG-API's rules: it waits up to 5 minutes for an EV6 to start warming and 2 minutes for other cars.
After Precondition Now ends, or if the car didn't start warming, preconditioning for a charger waits until you use
Precondition Now again.

## Pair your iPhone

1. Open **Numen** on the head unit and tap **Pair New Phone**. A QR code shows for 2 minutes.
2. On your iPhone, open Numen › Settings › Head Unit › **Connect** and scan the code.
3. The head unit shows *iPhone is paired*. From now on Numen connects by itself whenever CarPlay does.

Up to four phones can be paired. Remove one from the head unit's phone list, or from Numen.

## How it works

- **Over CarPlay's own connection.** Wireless CarPlay puts your iPhone on the head unit's Wi-Fi, and wired CarPlay makes a
  small network over the cable. The package finds the phone there and connects to Numen, which listens while CarPlay is up. The head unit opens no port of its own, and nothing
  goes to the internet or any server.
- **Paired with a one-time code.** The QR code carries a single-use secret. Pairing turns it into a key that only your
  phone and this head unit hold. Every message after that is signed with it, so another device on the Wi-Fi can't send
  the car commands or pretend to be your phone.
- **Read from the car itself.** The package reads the same services the car's own apps use (the EV, door and cluster
  services). It changes nothing in the car's software and needs no other package.
- **Sends only what changed.** After Numen subscribes, the head unit sends one full status, then only what changes, at
  most once a second. Door, lock and window changes go out the instant they happen.
- **Battery warming** uses the same calls the car's own navigation makes when it routes to a fast charger. It only
  starts while the car isn't already warming, and only stops what it started.

### Walk-Away Lock

Turn it on with the switch on the head unit's Numen screen. Numen then switches off its own walk-away lock (and the
WiCAN's) so the car only ever gets one lock.

- It arms when you switch the car off, and waits for a door to open and shut (someone got out).
- It reads your phone's Wi-Fi signal at the head unit. When the signal stays weak for a few seconds, or drops sharply,
  and every door and the trunk are shut, it locks the car, once.
- It never locks while the car is on, out of Park, with a door open, or when it can't read the doors or the lock.
- A phone that just disappears while its signal is still strong (the Wi-Fi switching off, someone still in the car)
  doesn't lock the car.
- Unlocking the car re-arms it.
- While ccNC's Dog Mode is on it pauses: ccNC locks the car.
- It needs wireless CarPlay. With a cable, Numen keeps using its own walk-away lock.

The head unit stays on for a few minutes after you walk away, which is how it sees you go.

## Troubleshooting

Tap **Setup Log** on the head unit's Numen screen. It lists what the package found on your car at start-up (each reading
and whether it works) and every connection, so it's the first thing to send when something doesn't work.
