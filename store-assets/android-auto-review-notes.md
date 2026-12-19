# Android Auto review notes

Paste the sections below into Play Console: App content > App access (instructions), and the Android Auto review notes.

## What the app is

StarPilot for Android Auto is a navigation app for drivers with a comma device running StarPilot (openpilot). Routes,
turn-by-turn guidance and the drive map come from the comma through the StarPilot Galaxy phone app. Without that
hardware the app runs a built-in demo, described below.

## How to review without a comma device

1. Open StarPilot on the phone and turn on **Test Mode** ("Explore sample controls without Galaxy or hardware").
   Or, on the car screen, tap **Try demo** in the action strip.
2. Connect to Android Auto or the Desktop Head Unit. The map opens with a simulated car **parked** on a demo street.
3. Tap **Where to?**, search any word (for example "coffee"), and pick a result to start guidance. The simulated car
   drives the route with turn cards, lane guidance, voice prompts and an arrival estimate.
4. Android Auto's own test drive (developer settings) also starts a simulated route.

No sign-in, account or payment is needed in Test Mode.

## Map surface (NF-2)

The surface draws only map content and drive information:

- Road lines from stored map tiles, the route, and the destination.
- Mapped stop signs, traffic lights and yield signs on the car's road, from the same map tiles. A mapped light is shown
  red only while openpilot plans to stop for it; it is never shown green.
- Where openpilot plans to stop, as a line on the road.
- Lane lines, nearby vehicles and the vehicle ahead as simple shapes from the driver-assist system's measurements.
- Speed, set speed and the posted speed limit in the corner.

The app never shows camera images or video. The camera object detector (people, cyclists and its light colours) is
turned off in this build.

## Driver-assist settings

The Galaxy screens show StarPilot's settings. Settings change how the driver-assist system drives, so they can only be
changed while the car is in Park or switched off. While driving, a change is refused with "Settings change how
openpilot drives. Change them when parked." In Test Mode the simulated car is in Park until a route starts, so both
states can be checked: change a setting before starting a route, then try again while the demo drives.

## Contact

Reply through Play Console if anything in the demo does not work as described.
