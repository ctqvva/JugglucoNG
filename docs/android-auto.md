# Android Auto glucose screen

JugglucoNG can show the current glucose value, trend arrow and rate, and the
measurement time directly on Android Auto through the Android for Cars App
Library (`CarAppService` + `PaneTemplate`). The screen reads the same
`CurrentDisplaySource` snapshot as the phone dashboard and widgets, refreshes
every 30 seconds while visible, and has a manual refresh action. It does not
consume an inter-app broadcast, so GlucoDataHandler is not required.

A reading older than the app's normal glucose timeout is not presented as
current; the screen says there is no current reading instead.

The pane keeps exactly one row with a stable title in every state (loading,
no current reading and live reading). The changing value, trend arrow and
state text live in the row text, because `PaneTemplate` only treats an update
as a refresh while the pane title, row count and row titles stay the same;
changing titles would count as new templates and can exhaust the host's
template quota until it closes the screen.

## Category and distribution limits

Google does not offer a health or CGM category for Android Auto. The supported
categories are media, communication, navigation, point of interest, IoT,
weather and games (while parked). This implementation declares IoT — a
connected sensor exchanging data — as the closest supported category. That is
an experiment, not a claim that Google will accept a glucose screen in that
category during Play review.

Two distribution rules matter for testing:

- Android Auto's developer "unknown sources" option applies to media,
  messaging notifications and parked apps. It does **not** apply to apps built
  with the Car App Library.
- In a real vehicle, a Car App Library app must be installed from a trusted
  source such as Google Play (internal app sharing or an internal/closed test
  track avoids the full production review). A sideloaded GitHub APK should
  therefore be expected **not** to appear in a real car's Android Auto
  launcher, even though the code is present.

Use the Desktop Head Unit (DHU) for development testing of the template
screen, including that the template step counter stays put through more than
five distinct readings and a stale-to-fresh transition. Real-car validation
needs a trusted-source install and a check that the value, trend, measurement
age, refresh and no-reading state all behave as on the phone.
