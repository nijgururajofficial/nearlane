# Pairing and reconnecting

## Pairing

1. On the Mac, choose **Pair a Phone**. A QR code appears. It works once and expires after 2 minutes.
2. On the phone, tap **Scan Pairing Code**. A phone without a camera can paste the link from **Copy Link**.
3. Both screens show the same 6-digit code. Click **Codes Match** on the Mac and tap it on the phone, in either order, within 60 seconds.

Cancelling on either side, a timeout or a dropped connection leaves nothing saved. The one exception: if the connection drops in the instant after the Mac saves, the Mac may list a phone that never finished. Unpair it there and pair again.

## Reconnecting

The phone connects, the Mac listens. The phone service connects whenever it is not connected.

- **Waiting.** It retries after 1, 2, 4, 8, 15, 30, 60, 120 and then every 300 seconds. When the Mac is probably somewhere else, because the phone is on another network, the last step is 900 seconds. With no network it doesn't try at all.
- **Trying at once.** It retries immediately when the phone joins a network, its address changes, Bonjour finds the Mac at a new address, the screen turns on, or Nearlane opens.
- **Several addresses.** It tries the last one that worked first and starts on the next after 0.4 seconds. The first that proves to be the Mac wins.
- **Looking again.** Android can stop looking for the Mac without saying so. While disconnected, the phone starts the search afresh every 5 minutes, or after 30 seconds if Android refused.
- **While the phone sleeps** an alarm wakes it for the next try. Android's deep sleep allows about one every 9 minutes.
- **Mac sleep and quit.** The Mac tells the phone before it sleeps or quits, so the phone says so instead of guessing. On waking, or when the Mac's own network changes, it listens again and announces itself.
- **Dead connections.** Both sides ping every 15 seconds and close after 40 seconds of silence. While the phone's screen is off this becomes 60 and 150 seconds, because each message wakes the phone. When the screen turns on or a notification arrives, the phone checks right away and gives the Mac 6 seconds to answer.

The Mac reuses its last port when it can. The service starts after pairing, when the app opens, after the phone restarts and after an app update. If someone force-stops Nearlane in Android settings, it stays stopped until they open it.

## Where it works

Both devices have to be on the same private IPv4 network. That includes most home and office Wi-Fi. It doesn't work over IPv6 only, across the internet, or through Tailscale. A phone pairs with one Mac. A Mac can have several phones.

## Unpairing

Unpairing works from either side and takes effect there immediately. If the other device is away, it forgets at the next contact. After unpairing on the phone, the service keeps trying to tell the Mac for a minute, then tries again whenever the app opens.

## When it doesn't connect

Both apps name the reason they can see:

| Reason | Shown on | What to do |
|---|---|---|
| No network | The device without one | Join the Wi-Fi |
| Another network | Phone | Join the Mac's Wi-Fi. Guest and some office networks keep devices apart |
| Mac asleep, or Nearlane quit there | Phone | Wake the Mac or open Nearlane |
| No answer | Phone | Check the Mac is awake and that its firewall allows Nearlane |
| The code points to an internet address | Phone, while pairing | Put both on a private network, such as home Wi-Fi |
| Something on the phone blocks it | Phone | Usually a VPN or firewall app. Allow local network access there |
| Local network access is off | Mac | System Settings, Privacy & Security, Local Network |
| Versions don't match | Both | Update the one named. The pairing is kept |
| Stopped to save battery | Phone, under Runs in the background | Follow the steps for the phone's maker |

## Testing in the Android emulator

The emulator reaches the Mac's address, so pairing and reconnecting work. It did not find the Mac over Bonjour in our test, so discovery has to be checked on a real phone. To test the scanner, start the emulator with `-camera-back imagefile:<path to a picture of the QR code>`.
