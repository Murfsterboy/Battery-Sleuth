# Battery Sleuth

An Android app that shows what's draining your battery, and controls charging through a smart
plug in Home Assistant.

**Install:** open [Releases](https://github.com/Murfsterboy/Battery-Sleuth/releases) on your phone,
download `BatterySleuth.apk` and open it. It installs over an earlier version and keeps your settings.

Android doesn't let ordinary apps read its per-app battery figures, so Battery Sleuth works
them out: each time the battery drops 1% while unplugged, it checks (through usage access)
which app was on screen since the previous drop, or whether the screen was off, and shares
that 1% out by time.

- **Main screen**: battery chart with a timeline of which app was on screen (tap or drag to
  inspect a moment), apps ranked by battery used with drain per hour and measured mA, how fast
  the battery drains with the screen off, apps busy in the background while asleep, and
  battery health (capacity estimate, time spent at 100%).
- **App pages**: battery used per day for 14 days, how heavy the app is compared with your
  average, buttons to restrict it, and before/after tracking once you change a setting.
- **Precise mode**: reads the battery current every 30 s while the screen is on.
- **Alerts**: unusually fast drain (with the likely cause), hot battery, and a morning report.
- **Charge limit**: at 70–90% it switches off the charger's smart plug through Home Assistant
  (REST API, `homeassistant.turn_off` on any switch/light/input_boolean entity), or reminds you
  to unplug. Optionally switches it back on at a low level; "Charge to 100% this time" skips it once.
- **Top up overnight**: between 9 pm (or your chosen overnight hour) and 10 am, charges again once
  the battery has dropped 5, 10 or 15% below the limit. Wakes the phone
  about every 15 minutes to check, as Android otherwise cuts off the network in deep sleep. If no
  power arrives, the phone isn't on the charger, so the plug goes off again and it retries later.
- **Charging log** (in Settings): what was done with the plug and why.
- **Travelling tomorrow**: a button on the main screen that charges to 89% until noon on the day.

## Making changes

- Every push to `main` runs the tests, builds the app and replaces the download in Releases.
- Raise `versionCode` and `versionName` in `app/build.gradle.kts` for each new version.
- Keep `app/sleuth.keystore`: without the same key, new versions won't install over the old one.
- Run the tests with `./gradlew testDebugUnitTest` (no phone needed).

| File | What it does |
| --- | --- |
| `ChargeControl.kt` | The charge limit and switching back on when low |
| `TopUp.kt` | Overnight top-up and "Travelling tomorrow" |
| `SmartCharge.kt` | Timing overnight charging to the next alarm |
| `HomeAssistant.kt` | Switching the smart plug |
| `MonitorService.kt` | Background battery monitoring |

This app used to live in the AppPilot repo, on the branch `claude/loving-goodall-fptkhs`.
