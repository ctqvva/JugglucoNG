# Product

<!-- impeccable:product-schema 1 -->

## Platform

android

## Users

People with diabetes who follow their glucose throughout the day on an Android phone or Wear OS watch are the primary users. Caregivers and family members can follow shared readings. DIY integrators connect JugglucoNG to Nightscout, other apps, or their own tools.

## Product Purpose

JugglucoNG brings continuous glucose monitoring into one app. People can check their latest reading, see how it is changing, get alerts, and review their history. A successful glance tells them the glucose value, its direction, and how recent the reading is. If a reading is stale or unavailable, the app must make that clear.

## Positioning

JugglucoNG supports direct connections to multiple CGM brands and can run multiple compatible sensors at once. The same app also supports following a remote source. Direct monitoring can run locally when the sensor and its setup support it. Some integrations depend on manufacturer services, and sharing is optional.

## Operating Context

- People use the app for quick checks during daily activities and overnight. Monitoring continues in the background. Readings can appear on the dashboard, watch, notification, widget, floating overlay, and always-on display where supported.
- Adding, replacing, or overlapping sensors is part of regular use. Followers check the same glucose information using a shared source such as Nightscout or a mirrored phone.
- Reviewing history is a separate task from checking current glucose. People can review charts, reports, and journal entries for meals and insulin over a longer period.

## Capabilities and Constraints

- JugglucoNG is experimental software. Users should verify clinically significant readings using the manufacturer's official system or another appropriate method. Treatment decisions require independent verification.
- Supported sensors, setup requirements, and available data vary by model and region. Sensor firmware and service changes can affect compatibility.
- Glucose displays support mg/dL and mmol/L. Values, deltas, and thresholds need to stay consistent with the selected unit across surfaces.
- Direct monitoring, follower mode, and sharing are distinct workflows. Optional integrations include Nightscout, phone-to-phone mirroring, and app broadcasts. The app also supports local data export and import.

## Evidence on Hand

- [README](README.md) records supported sensors and data sources, main workflows, and intended use.
- [App screenshot](docs/assets/juggluco_screenshot.png) and [launcher icon](Common/src/main/res/mipmap-xxhdpi/ic_launcher_round.webp) show the existing product and identity.
- [Phone-to-phone sharing guide](docs/clone.md) documents sender and receiver setup. The [layout notes](docs/low-dpi-layout/README.md) document behavior on narrow screens and at larger font sizes.

## Product Principles

1. Make current glucose, direction, reading age, and active alerts easy to find at a glance.
2. Keep the source and freshness of readings clear when sensors overlap, connectivity drops, or users follow a remote source.
3. Keep data local by default and let users choose where to share it.
4. Give people a consistent monitoring workflow across sensors while making model-specific requirements clear when they matter.
5. Prioritize the same essential information on phone and watch. Fit interactions to each device.

## Accessibility & Inclusion

Support large system fonts, narrow displays, and long or right-to-left translations. Keep essential readings and actions legible and usable when labels need to wrap or controls need to stack. The app supports spoken alarms as well as visual, audible, and vibration-based feedback.
