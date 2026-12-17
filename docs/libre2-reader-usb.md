# FreeStyle Libre 2 reader over USB

JugglucoNG can import the Abbott FreeStyle Libre 2 handheld reader (USB `1A61:3950`) when it is plugged into the phone with a USB OTG cable. It is a read-only importer: the reader is read with the `$history?` and `$arresult?` queries over its encrypted HID session, and nothing on the reader is changed.

Code: `Common/src/mobile/java/tk/glucodata/reader/`.

## Flow

1. Android asks which app opens the reader; tick *Always* to skip that step next time.
2. The dialog connects and reads the reader. Right after plug-in the reader may answer with garbage for 20–40 s, so the handshake is retried for about a minute and a half.
3. A review shows what is new since the last import of that reader: the number of glucose readings, and every journal entry to be, each with a checkbox. The insulin for rapid-acting and for long-acting doses is chosen with chips; the choice is remembered, as is the glucose checkbox.
4. *Import* writes what is ticked and shows how much was added. Unticked items are not offered again, as with the pen import.

## Where the data goes

- **Glucose** (15-minute history and scans; a scan wins over a historic point in the same minute) is stored as imported history (`__imported_csv__`, `GlucoseReadingSource.IMPORT`), the same as a CSV import. An imported row that already exists is never overwritten. The chart's existing display merge hides imported rows where a sensor has a reading in the same minute.
- **Insulin, carbs, strip tests and notes** become journal entries with the source `READER` (*From Libre reader*). Like the meter and pen sources, these are the phone's own entries: the app's existing uploaders send them to Nightscout, LibreView and Clarity when those are on, Clone shares them, and deleting one deletes it on Nightscout too. Strip tests count as calibration points only when *Calibrate from BG entries* is on, like any other blood glucose in the journal.

When the phone is locked in restricted mode without journal access, only glucose is imported.

Nothing is sent anywhere directly. Health Connect and glucose upload to Nightscout are not part of this importer.

## Identity, repeats and failures

- Every journal entry carries a source record id made of the reader serial, the record number, the reader's own wall-clock minute and the kind (`libre-reader:<serial>:<rid>:<yyyyMMddHHmm>:rapid`). It does not depend on the phone's time zone, so travelling does not import old entries again. An entry whose id is already in the journal is left alone, edits included.
- Each reader serial has a mark: the newest record number and its minute. Only newer records are offered. A reset reader (its mark is past every record, or names another minute) is offered in full again; the ids stop doubles.
- The mark moves only when everything ticked was written; otherwise the same records are offered at the next plug-in.
- Times are the reader's local clock read in the phone's current time zone and cut to the minute. A reader whose clock is set to another zone shifts its points by that offset.

## Entries written by hand

A dose or meal is often written down both on the reader and in the app. A hand-written insulin or carbs entry with the same amount within 15 minutes is proposed as the same one, nearest first and each used once, as the pen import does; insulin must also be the insulin chosen for that kind of reader dose. The review marks such an item *replaces HH:MM*. Importing it keeps the hand-written row (and its note) and gives it the reader's time and id, as `adoptPenDose` does; unticking the item leaves the entry as it was. Nothing is discarded silently.

The same amount from a device (a pen dose read over NFC, a Nightscout treatment, a meter reading) is the same injection or meal recorded twice. Such an item starts unticked, with that source's icon and time on its row, so the dose does not count twice toward active insulin; ticking it imports it anyway. A device entry is never taken over.

## Limits

- LibreView upload of the reader itself is not possible: the desktop driver sends a payload encrypted by a closed vendor library.
- Other Libre readers use different product IDs and are not matched.
- Replies from the reader are capped at 8 MiB and five minutes per query, keepalives included.
- Tested on a FreeStyle Libre 2 reader (firmware reporting `ADC Reader 2.00`) on Android 16.

## Sources

- Protocol: a Kotlin port of [freestyle-hid](https://github.com/glucometers-tech/freestyle-hid) (Apache-2.0).
- Keys: [freestyle-keys](https://github.com/glucometers-tech/freestyle-keys) (0BSD; its authors claim no copyright in these protocol constants).
- The record layout was checked against LibreView's CSV export of the same reader.
