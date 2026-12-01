# Phone Bridge

Lets your own computer (or your AI on it) read an Android phone's photos and files over Tailscale, with no cable, no Wireless debugging and no developer options. Read-only.

- `phone-bridge/`: an Android library. `BridgeService` listens on the phone's Tailscale address only (never the LAN), port 8799; `BridgeServer` answers `GET` with a bearer token.
- Routes: `/photos?n=5` (newest camera photos), `/photos/latest`, `/files?path=DCIM`, `/file?path=DCIM/Camera/x.jpg`. Nothing outside shared storage; no writes.
- Use it from your app: ask the user for all-files access (`ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION`) and notifications, then `BridgeService.start(context, token)`. Show `BridgeService.status` and call `BridgeService.stop(context)` for the off switch. Keep the token in your build secrets, never in the repo.
- From your computer: `curl -H "Authorization: Bearer $TOKEN" http://<phone's Tailscale IP>:8799/photos/latest -o photo.jpg`

Limits: off after a phone reboot and after 4 hours; Android may pause the network while the phone idles with the screen off; photos keep their GPS data; the token is the only lock for anyone on your tailnet. Google Play asks you to justify all-files access and the special-use foreground service.

Test: `cd phone-bridge && gradle :bridge:testDebugUnitTest` (JDK 17, Android SDK).
