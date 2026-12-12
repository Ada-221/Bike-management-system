# Rider mobile app

Android app for riders of the E-Bike/Scooter Sharing Fleet Management System.

**Week 4 status:** the rider finds vehicles around their phone's GPS position or a chosen area,
in a list or on a zoomable map, and rents and returns them through `fleet-management-service`,
following the fleet API contract ([`api/fleet-api.yaml`](../api/fleet-api.yaml)). The Week 4
backend errors for simultaneous requests and overload are handled, and rental conflicts are
tested against the real backend. Demo mode (in-memory data that follows the backend's rules) is
the default; a build setting switches to the backend.

### What the rider can do

- **Choose where to search:** **My location** (the phone's GPS, the default) or an area from
  `GET /zones` (City Center, South Station). Without location permission, or with location
  switched off, the app explains why and offers **Allow location**, **Open settings** or
  **Turn on location**, and areas still work. When the phone moves more than 100 m, the search
  runs again from the new position.
- **Find vehicles:** nearby rentable vehicles, closest first, filtered by type (All, E-bikes,
  E-scooters) and search radius (500 m, 1 km, 2 km, 5 km). Pull down to refresh; the list also
  refreshes itself every 30 seconds while visible. An empty result offers **Search within …**
  the next larger radius.
- **Map:** the **List / Map** switch shows the same vehicles on a street map (MapLibre with free
  OpenFreeMap tiles): green dots for e-bikes, purple for e-scooters, labels when zoomed in, the
  rider as a blue dot, the search radius as a dashed circle and the areas as grey circles. Pinch
  or **+ / −** to zoom, the location button to go back to the rider. Tapping a vehicle opens a
  card with its type, distance, battery and **View details**. The list stays available if the
  map cannot load. With the phone on its side, the controls move to a panel on the left so the
  map or list keeps the full height.
- **Check a vehicle:** battery level with a colour bar (green from 50%, amber from 20%, red
  below), when the battery was measured, with a warning when the reading is over 15 minutes old,
  and the status. A vehicle that can't be rented says why: someone else is riding it, battery
  below 20%, or maintenance.
- **Ride:** a ride timer, the vehicle's current battery, and a warning if the vehicle reports a
  fault during the ride (the ride stays returnable, as in the contract). The screen refreshes
  every 30 seconds. A ride that already ended elsewhere links to its summary.
- **Errors:** each contract error has its own message. After a refusal because the vehicle
  changed, the screen reloads it, so the rider sees its current status. "You already have a ride
  in progress" offers **Go to my ride**. A failed refresh keeps the last data on screen and
  says it couldn't update. While a rental starts or ends, the button says so ("Starting your
  ride…", "Returning…") and can't be tapped twice.

## Rider flow

```
Available vehicles (list or map) -> Vehicle details -> Active ride -> Ride summary -> Available vehicles
```

| Screen | Route | What the rider does | API calls |
|---|---|---|---|
| Available vehicles | `vehicles` | Chooses GPS or an area, filters, switches list/map, picks a vehicle, or resumes a ride from the banner | `GET /zones`, `GET /rentals?riderId=…&status=ACTIVE`, `GET /vehicles/nearby?lat=…&lon=…&radiusMeters=…` |
| Vehicle details | `vehicles/{vehicleId}` | Checks battery, its age and status, starts a rental | `GET /vehicles/{id}`, `POST /rentals` |
| Active ride | `rentals/{rentalId}/active` | Watches ride time, battery and faults, returns the vehicle | `GET /rentals/{id}`, `GET /vehicles/{id}`, `POST /rentals/{id}/return` |
| Ride summary | `rentals/{rentalId}/summary` | Sees times, duration (to the second) and battery, finishes | `GET /rentals/{id}`, `GET /vehicles/{id}` |

The ride screens call `GET /vehicles/{id}` because the `Rental` schema only has `vehicleId`.

The vehicle list always stays at the bottom of the back stack, and each rental step replaces the one before it. Pressing Back during a ride therefore goes to the list, not to "Start rental", and the ride can be reopened from the banner.

## How the app follows the contract

- **IDs** are the contract's prefixed strings (`veh_001`, `rnt_001`), treated as opaque.
- **Freshness:** battery age comes from `lastBatteryAt`, never from `lastTelemetryAt`, which the
  contract says only records activity.
- **Rider identity:** there are no accounts, so each installation generates a `riderId`
  (`rider-<UUID>`) and keeps it. A ride in progress is found again after the app restarts, and
  two emulators act as two different riders.
- **Starting a rental** sends an `Idempotency-Key`. The key is reused when the rider taps again
  after a network failure, so a retry cannot start a second rental. After a refusal nothing was
  created, so the next tap gets a new key.
- **Returning** sends where the vehicle was parked. Returning is idempotent in the contract, so
  retrying is safe.
- **Errors:** messages are chosen from the contract's `Error.code` (`VEHICLE_NOT_AVAILABLE`,
  `BATTERY_TOO_LOW`, `RIDER_HAS_ACTIVE_RENTAL`, `NOT_FOUND`, `IDEMPOTENCY_KEY_REUSED`,
  `VALIDATION_ERROR`, `MISSING_IDEMPOTENCY_KEY`, `CONFLICT`, `CONCURRENT_MODIFICATION`), never
  from the server's text. Network failures and server errors show a message, and screens that
  fail to load offer **Try again**.
- **Temporary failures (Week 4):** `503 SERVICE_BUSY` and `409 CONCURRENT_MODIFICATION`, which
  the contract marks as safe to retry, are retried once automatically after a short pause
  (`Retry-After`, at most 3 seconds). If the retry also fails, the rider sees "The server is
  busy" or "Someone else was using this vehicle at the same moment". A busy rental start keeps
  its `Idempotency-Key`, so the next tap repeats the same request; `CONFLICT` is not retried.
- **Demo data** checks a rental in the backend's order: vehicle status, then battery, then the
  rider's active ride. Like the backend, it keeps vehicles under 20% in maintenance.
- **Location:** Android's own `LocationManager` (GPS, or the network provider with approximate
  location), so no Google Play services are needed. GPS is only used while **My location** is
  chosen and the app is visible. A return sends the phone's GPS position, or, with an area
  chosen or no GPS, the vehicle's last reported position. Zones come from `GET /zones` on the
  fleet URL (owned by `location-service`).
- Every request carries an `X-Correlation-Id` header, which the contract allows, to help trace
  requests in backend logs.

## Requirements

- JDK 17 on `PATH`, or as `JAVA_HOME`. Gradle 8.9 does not run on Java 23 or newer; in Android
  Studio, set **Settings → Build Tools → Gradle → Gradle JDK** to a JDK 17.
- Android SDK. Gradle downloads platform 35 on the first build if the SDK licences are accepted
- An Android Studio release that supports Android Gradle Plugin 8.7 or newer (Ladybug or later)
- A device or emulator running Android 8.0 (API 26) or newer

## Setup

Create `rider-app/local.properties` with your SDK location. This file is ignored by Git. You can skip this step if `ANDROID_HOME` is set, or if you open the project in Android Studio.

```properties
sdk.dir=C\:\\Users\\<you>\\AppData\\Local\\Android\\Sdk
```

### Choosing the data source

With no setting, the app uses in-memory demo data. To use a backend, add its API base URL to
`local.properties`, then rebuild:

```properties
# The host machine's port 8080, as seen from the Android emulator
rider.backendUrl=http://10.0.2.2:8080/api/v1/
```

Or pass it for one build: `./gradlew installDebug -Prider.backendUrl=http://10.0.2.2:8080/api/v1/`.

The map style defaults to OpenFreeMap's free "liberty" style, which needs no API key. Another
MapLibre style can be set with `rider.mapStyleUrl` in the same way.

Debug builds allow plain HTTP only to `10.0.2.2`, `localhost` and `127.0.0.1`
(`app/src/debug/res/xml/network_security_config.xml`). A physical phone reaching a laptop over
Wi-Fi needs the laptop's address added there.

### Running against the local backend

From the repository root, on a branch that contains the Week 4 backend
(`feature/fleet-domain-model`), start the fleet and location services with PostgreSQL and Kafka:

```bash
docker compose up --build -d --wait fleet-management-service location-service
```

The `dev` profile only creates zones, so register some vehicles in an area, for example in
City Center:

```bash
curl -X POST -H 'Content-Type: application/json' http://localhost:8080/api/v1/vehicles \
  -d '{"label":"EB-001","type":"E_BIKE","batteryPercent":92,"latitude":48.2102,"longitude":16.3598}'
```

Stop it with `docker compose down`; add `-v` to also delete the database.

### Location on the emulator

The emulator has no real GPS. Allow location when the app asks, then set a position in the
emulator's **⋯ → Location** panel, or from a terminal (longitude first):

```bash
adb emu geo fix 16.3600 48.2100
```

The demo zones and vehicles are in Vienna, so a real position elsewhere finds nothing nearby;
choose **City Center** or **South Station** instead.

If the emulator closes itself when the map opens, it is the emulator's graphics, not the app:
cold boot it (**Device Manager → ⋮ → Cold Boot Now**), or set **Graphics** to **Software** in
the device's settings.

## Commands

Run these from `rider-app/`. On macOS or Linux, use `./gradlew` instead of `gradlew.bat`.

```bash
gradlew.bat assembleDebug
```

```bash
gradlew.bat testDebugUnitTest
```

Run the rider flow tests with a device or emulator connected:

```bash
gradlew.bat connectedDebugAndroidTest
```

The debug APK is written to `app/build/outputs/apk/debug/app-debug.apk`.

## Tests

| Test | Where it runs | What it covers |
|---|---|---|
| `FakeRiderRepositoryTest` | Computer | Demo data follows the backend's rules: nearby radius and order, measurement times, check order, one active ride per rider, maintenance refusals, faults during a ride, idempotent start and return |
| `HttpRiderRepositoryTest` | Computer, with OkHttp MockWebServer | The requests the app sends (paths, query including `radiusMeters`, `Idempotency-Key`, bodies), how it reads the contract's example responses, timestamps and errors, `GET /zones`, and the one automatic retry for `SERVICE_BUSY` and `CONCURRENT_MODIFICATION` (same key, capped pause, no retry for other refusals) |
| `AgeTest`, `DurationPartsTest` | Computer | Rounding of battery-reading age and the stale limit; splitting ride durations |
| `RiderPositionStateTest`, `MapGeometryTest` | Computer | Which position is searched from and returned at; zone and radius circles and the map's zoom |
| `RiderFlowTest` | Device or emulator | The screens: full flow, Back behaviour, type and radius filters, empty results, battery age, not-rentable reasons, fault warning, refusals with **Go to my ride**, a vehicle that changed or was taken meanwhile, double taps, busy server and simultaneous changes, return at the phone's position, network failure and retry, failed refresh |
| `LocationAndMapTest` | Device or emulator | No permission, location off, waiting for GPS, moving, choosing areas, areas failing to load, one **Try again** when nothing loads, wider search, the map's vehicles, filters, area and zoom buttons, split screen |
| `LiveRentalConflictTest` | Device or emulator, with the real backend | Ten riders tapping one vehicle at once (one ride, nine clear refusals), double submit with one key, rented, low-battery and unknown vehicles, a second ride, zones. Skipped when no backend is configured or running |
| `DurationTextTest` | Device or emulator | Duration wording |

## Project layout

```
app/src/main/java/com/cebp/rider/
  model/          Vehicle and Rental, matching the contract schemas
  data/           RiderRepository interface, RiderException, demo implementation,
                  rider ID store and the rider's position
  data/remote/    Retrofit API definition and the HTTP implementation
  navigation/     Routes and the back-stack rules
  ui/screens/     One file per screen
  ui/location/    The rider's position: GPS or a chosen area
  ui/map/         The MapLibre vehicle map and its geometry
  ui/components/  Shared scaffold, loading/error/retry and label helpers
app/src/debug/    Debug-only network settings for a local backend
```

## Technology versions

The definitive list is in `gradle/libs.versions.toml`.

| Technology | Version |
|---|---|
| Kotlin | 2.0.21 |
| Android Gradle Plugin | 8.7.3 |
| Gradle | 8.9 |
| Jetpack Compose BOM | 2024.12.01 |
| Navigation Compose | 2.8.5 |
| Retrofit (with kotlinx.serialization converter) | 2.11.0 |
| OkHttp (and MockWebServer for tests) | 4.12.0 |
| kotlinx.serialization JSON | 1.7.3 |
| MapLibre Android SDK | 12.3.1 |
| Espresso / AndroidX Test JUnit | 3.7.0 / 1.3.0 |
| minSdk / targetSdk | 26 / 35 |

Retrofit, OkHttp and kotlinx.serialization were added in Week 2 for the backend connection.
MapLibre was added in Week 4 for the map, as agreed by the team; with OpenFreeMap tiles it needs
no account or API key.
Espresso moved from 3.6.1 to 3.7.0 because every UI test failed with 3.6.1 on an API 37
emulator (`NoSuchMethodException: InputManager.getInstance`).

## Known limitations

- Vehicles on the map move only when the backend reports new positions; the telemetry simulator
  does not move vehicles yet (planned by the telemetry owner).
- Updates arrive by refreshing (pull, or every 30 seconds), not pushed live; the backend's SSE
  streams are used by the dashboard.
- The map needs an internet connection for its tiles; the list works without it.
- Demo data is in memory and resets when the app process ends.
- The vehicle type filter runs in the app, because `GET /vehicles/nearby` has no type parameter.
- Ride durations are computed from the backend's start and end timestamps, to the second. Texts
  are English only.
