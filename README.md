# Net Alarm

Family alarms you can set and stop for each other from any device. Stopping a ringing alarm always needs the family password.

## Run the server (on the home PC)

```powershell
node server.js setpass YourFamilyPassword
node server.js
```

To reach it from outside the house (e.g. from work), in a second window:

```powershell
cloudflared tunnel --url http://localhost:8080
```

It prints an `https://….trycloudflare.com` address. Open that on any device, or type it into the Android app.
That address changes every time cloudflared restarts; in the app use the menu → **Change server**.

## Android app

Download: https://github.com/bgwgames/net-alarm/releases/latest/download/net-alarm.apk

GitHub builds it on every push to `master`. On the phone: open the link, allow installing from the browser, open the app,
enter the server address, log in, pick whose phone it is. Accept the battery and notification prompts: without them
alarms set remotely can arrive late. Alarms reach a sleeping phone within about 10 minutes, so set them at least 15 minutes ahead.

## Sounds

Drop `.mp3`, `.ogg`, `.wav` or `.m4a` files into `sounds/`. They show up in the **Sound** list when setting an alarm.
The web page picks them up when the server restarts; the Android app needs a new build (commit and push).
No sound chosen = the built-in siren.

## Tests

```powershell
node test.js
```

The Android unit tests run in the GitHub build.
