"""Structural checks for the Watch Face Format package in watchface/.

These run in the plain-Python CI job (no Android SDK), so they cannot
replace the aapt2 build in the compile job or on-watch testing. What
they pin down is the contract that broke in the first hand-built test
package and would break silently again:

- only complication types that exist in Watch Face Format (the chart
  slot first used the legacy LARGE_IMAGE name, which WFF does not
  have; the type is PHOTO_IMAGE there);
- every supported type has a rendering, and the glucose slot renders
  both the value text and the trend-arrow image (the provider sends
  the arrow as an image, not as part of the text);
- the preset default providers are real complication services in the
  wear manifest, offering the preset type;
- every shipped locale has the watch-face strings;
- the build script agrees with the manifest on version and SDK
  levels, and with Common/build.gradle on the target SDK;
- the glucose slot renders a dedicated image and the chart slot
  renders LONG_TEXT text (a text complication may have no image);
- the complication data carries the reading's deadline, so an expired
  value cannot stay on the face;
- the face is delivered by Watch Face Push (bundled default face +
  validation token + update receiver), not as a standalone sideload,
  which locked the Xiaomi Watch 5 picker three times;
- typography is the app's IBM Plex Sans as static Light/Bold files,
  the clock lighter than the value, and ambient mode dims the value
  and arrow as well as the clock;
- four customizable complication slots, including the original battery/steps,
  stay within the round bezel; glucose, chart and regional date stay fixed.
"""

from pathlib import Path
import re
import subprocess
import unittest
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[2]
WATCHFACE = ROOT / "watchface"
ANDROID = "{http://schemas.android.com/apk/res/android}"

# Complication types defined by Watch Face Format. LARGE_IMAGE is the
# pre-AndroidX name for PHOTO_IMAGE and is not valid here.
WFF_TYPES = {
    "SHORT_TEXT",
    "LONG_TEXT",
    "MONOCHROMATIC_IMAGE",
    "SMALL_IMAGE",
    "PHOTO_IMAGE",
    "RANGED_VALUE",
    "GOAL_PROGRESS",
    "EMPTY",
}
# How the wear manifest's SUPPORTED_TYPES names map to WFF types.
LEGACY_TYPE_NAMES = {"LARGE_IMAGE": "PHOTO_IMAGE", "ICON": "MONOCHROMATIC_IMAGE"}


def parse(path):
    return ET.parse(path).getroot()


def wear_providers():
    """Component name -> set of WFF complication types it offers."""
    manifest = parse(ROOT / "Common/src/wear/AndroidManifest.xml")
    providers = {}
    for service in manifest.iter("service"):
        name = service.get(f"{ANDROID}name", "")
        for meta in service.iter("meta-data"):
            if meta.get(f"{ANDROID}name") == (
                "android.support.wearable.complications.SUPPORTED_TYPES"
            ):
                types = {
                    LEGACY_TYPE_NAMES.get(t.strip(), t.strip())
                    for t in meta.get(f"{ANDROID}value", "").split(",")
                    if t.strip()
                }
                providers[name] = types
    return providers


class WatchFacePackageTests(unittest.TestCase):
    def test_manifest_is_resource_only_wff(self):
        manifest = parse(WATCHFACE / "AndroidManifest.xml")
        self.assertEqual(
            manifest.get("package"), "tk.glucodata.ng.watchfacepush.glucose"
        )
        sdk = manifest.find("uses-sdk")
        self.assertGreaterEqual(int(sdk.get(f"{ANDROID}minSdkVersion")), 36)
        app = manifest.find("application")
        self.assertEqual(app.get(f"{ANDROID}hasCode"), "false")
        self.assertEqual(manifest.findall("uses-permission"), [])
        self.assertEqual(app.findall("service"), [])
        self.assertEqual(app.findall("activity"), [])
        props = {
            p.get(f"{ANDROID}name"): p.get(f"{ANDROID}value")
            for p in app.findall("property")
        }
        self.assertEqual(
            props.get("com.google.wear.watchface.format.version"), "4"
        )

    def test_empty_slots_use_literal_text_and_templates_have_parameters(self):
        face = parse(WATCHFACE / "res/raw/watchface.xml")
        for template in face.iter("Template"):
            self.assertTrue(template.findall("Parameter"), "WFF requires a Parameter in every Template")
        for slot in face.iter("ComplicationSlot"):
            empty = next(c for c in slot.findall("Complication") if c.get("type") == "EMPTY")
            self.assertEqual(["--"] if slot.get("slotId") in {"9", "5"} else [], [f.text for f in empty.iter("Font")])

    def test_validator_parser_requires_explicit_success(self):
        token = "A" * 43 + "=:MS4xLjA="
        success = f"No failing checks detected, generated token: {token}\n"
        parser = WATCHFACE / "validator-token.sh"
        def parse_output(output):
            return subprocess.run(["bash", str(parser)], input=output, text=True, capture_output=True)
        valid = parse_output("Successful check: CheckSuccess{name=APK signature validation}\n" + success)
        self.assertEqual(valid.returncode, 0)
        self.assertEqual(valid.stdout, token)
        failure = (
            "Could not validate xml: The content of element 'Template' is not complete.\n"
            "Failed check: CheckFailure{name=Watch Face Format validator run, category=WATCH_FACE_FORMAT}\n"
        )
        for output in (
            failure, failure + success, "Successful check: category=WATCH_FACE_FORMAT\n",
            "No failing checks detected, generated token: category=WATCH_FACE_FORMAT\n",
            "No failing checks detected, generated token: \n", success + success,
            "Validation unsuccessful\n" + success,
        ):
            with self.subTest(output=output):
                result = parse_output(output)
                self.assertNotEqual(result.returncode, 0)
                self.assertEqual(result.stdout, "")

    def test_watch_face_info(self):
        info = parse(WATCHFACE / "res/xml/watch_face_info.xml")
        preview = info.find("Preview").get("value")
        self.assertTrue(preview.startswith("@drawable/"))
        name = preview.removeprefix("@drawable/")
        self.assertTrue(
            (WATCHFACE / "res/drawable" / f"{name}.xml").exists(),
            f"preview drawable {name} missing",
        )
        # No declared category: the standalone sideloaded package
        # locked the Xiaomi Watch 5 picker after selection (verified
        # on device, three times, editable and fixed alike), so the
        # face is delivered by Watch Face Push and declares no
        # category. It is editable so the optional slots can be
        # changed; the glucose and chart slots stay fixed to the
        # JugglucoNG providers.
        self.assertEqual(info.find("Editable").get("value"), "true")
        self.assertIsNone(info.find("Category"))
        face = parse(WATCHFACE / "res/raw/watchface.xml")
        customizable = {
            slot.get("slotId"): slot.get("isCustomizable")
            for slot in face.iter("ComplicationSlot")
        }
        self.assertEqual(
            customizable,
            {"5": "FALSE", "9": "FALSE", "6": "FALSE", "3": "TRUE", "4": "TRUE", "7": "TRUE", "8": "TRUE"},
        )

    def test_slots_use_only_wff_types_and_render_each(self):
        face = parse(WATCHFACE / "res/raw/watchface.xml")
        slots = face.iter("ComplicationSlot")
        seen = 0
        for slot in slots:
            seen += 1
            supported = slot.get("supportedTypes").split()
            self.assertLessEqual(
                set(supported), WFF_TYPES, f"slot {slot.get('slotId')}"
            )
            rendered = {c.get("type") for c in slot.findall("Complication")}
            self.assertEqual(
                set(supported),
                rendered,
                f"slot {slot.get('slotId')} must render every supported type",
            )
        self.assertEqual(seen, 7)

    def test_no_legacy_large_image_type(self):
        text = (WATCHFACE / "res/raw/watchface.xml").read_text()
        # The comment explaining the legacy name may mention it; the
        # type attributes and expressions must not use it.
        self.assertNotIn('type="LARGE_IMAGE"', text)
        self.assertNotIn("LARGE_IMAGE ", text.split("-->", 1)[-1])
        self.assertNotIn("[COMPLICATION.LARGE_IMAGE]", text)

    def test_provider_manifest_uses_legacy_large_image_type(self):
        manifest = parse(ROOT / "Common/src/wear/AndroidManifest.xml")
        for service in manifest.iter("service"):
            for meta in service.iter("meta-data"):
                if meta.get(f"{ANDROID}name") == (
                    "android.support.wearable.complications.SUPPORTED_TYPES"
                ):
                    types = {t.strip() for t in meta.get(f"{ANDROID}value", "").split(",")}
                    self.assertNotIn(
                        "PHOTO_IMAGE", types,
                        f"{service.get(f'{ANDROID}name')} must advertise LARGE_IMAGE, not the WFF name",
                    )

    def test_preset_providers_exist_in_wear_manifest(self):
        providers = wear_providers()
        face = parse(WATCHFACE / "res/raw/watchface.xml")
        for slot in face.iter("ComplicationSlot"):
            policy = slot.find("DefaultProviderPolicy")
            self.assertIsNotNone(policy, f"slot {slot.get('slotId')}")
            component = policy.get("primaryProvider")
            if component is None:
                # Bottom slots default to a system provider instead.
                self.assertIn(
                    policy.get("defaultSystemProvider"),
                    {"WATCH_BATTERY", "STEP_COUNT", "DAY_AND_DATE", "EMPTY"},
                    f"slot {slot.get('slotId')}",
                )
                self.assertIn(
                    policy.get("defaultSystemProviderType"),
                    slot.get("supportedTypes").split(),
                )
                continue
            package, _, service = component.partition("/")
            self.assertEqual(package, "tk.glucodata.ng")
            # The wear manifest declares services relative to the app
            # package (".glucosecomplication.…").
            short = "." + service.removeprefix("tk.glucodata.")
            self.assertIn(short, providers, f"provider {service} not in wear manifest")
            provider_type = policy.get("primaryProviderType")
            self.assertIn(provider_type, slot.get("supportedTypes").split())
            self.assertIn(
                provider_type,
                providers[short],
                f"{service} does not offer {provider_type}",
            )

    def test_glucose_slot_uses_wide_multisensor_provider(self):
        face = parse(WATCHFACE / "res/raw/watchface.xml")
        slot = next(s for s in face.iter("ComplicationSlot") if s.get("slotId") == "5")
        policy = slot.find("DefaultProviderPolicy")
        self.assertTrue(policy.get("primaryProvider").endswith("BundledFaceValueDataSourceService"))
        self.assertEqual(policy.get("primaryProviderType"), "PHOTO_IMAGE")
        photo = next(c for c in slot.findall("Complication") if c.get("type") == "PHOTO_IMAGE")
        image = photo.find("PartImage")
        self.assertEqual(image.find("Image").get("resource"), "[COMPLICATION.PHOTO_IMAGE]")
        self.assertEqual(image.get("width"), slot.get("width"))
        self.assertEqual(image.get("height"), slot.get("height"))

    def test_chart_slot_matches_native_bitmap_dimensions_and_fixed_provider(self):
        face = parse(WATCHFACE / "res/raw/watchface.xml")
        slot = next(s for s in face.iter("ComplicationSlot") if s.get("slotId") == "9")
        self.assertTrue(slot.find("DefaultProviderPolicy").get("primaryProvider").endswith("BundledFaceChartDataSourceService"))
        provider = (ROOT / "Common/src/wear/java/tk/glucodata/glucosecomplication/BundledFaceChartDataSourceService.kt").read_text()
        self.assertIn(f'BUNDLED_CHART_WIDTH = {slot.get("width")}', provider)
        self.assertIn(f'BUNDLED_CHART_HEIGHT = {slot.get("height")}', provider)
        self.assertEqual(slot.get("supportedTypes"), "PHOTO_IMAGE EMPTY")

    def test_chart_spans_round_face_but_trace_is_bezel_safe(self):
        face = parse(WATCHFACE / "res/raw/watchface.xml")
        slot = next(s for s in face.iter("ComplicationSlot") if s.get("slotId") == "9")
        x, y, w, h = (int(slot.get(k)) for k in ("x", "y", "width", "height"))
        self.assertEqual((x, w), (0, 450))
        self.assertEqual((y, h), (204, 144))
        provider = (ROOT / "Common/src/wear/java/tk/glucodata/glucosecomplication/BundledFaceChartDataSourceService.kt").read_text()
        # Full-width linear plotting; the provider computes only a dynamic
        # margin for the actual per-lane endpoint at its absolute dial y.
        self.assertIn(f"BUNDLED_CHART_FACE_TOP = {y}f", provider)
        self.assertIn("BUNDLED_CHART_ENDPOINT_CLEARANCE = 5f", provider)
        self.assertNotIn("BUNDLED_CHART_PLOT_INSET_X", provider)

    def test_provider_data_expires_with_the_reading(self):
        data = (
            ROOT
            / "Common/src/wear/java/tk/glucodata/glucosecomplication"
            / "GlucoseComplicationData.kt"
        ).read_text()
        # Freshness is only checked when a provider is asked, so the
        # data itself must carry the reading's deadline.
        self.assertIn("setValidTimeRange", data)
        self.assertIn("TimeRange.before", data)
        self.assertIn("Notify.glucosetimeout", data)
        arrow = (
            ROOT
            / "Common/src/wear/java/tk/glucodata/glucosecomplication"
            / "ArrowValueDataSourceService.kt"
        ).read_text()
        # Value + arrow uses the shared expiring text builders; its
        # image forms still expire independently. Only the chart form
        # with an explicit time caption needs a measured-at title.
        self.assertIn("GlucoseComplicationData.valueArrowTextData(type, glucose", arrow)
        self.assertIn("setValidTimeRange(validRange)", arrow)
        self.assertIn("glucose.timeMillis + Notify.glucosetimeout", arrow)
        chart = (
            ROOT
            / "Common/src/wear/java/tk/glucodata/glucosecomplication"
            / "ChartComplicationBase.kt"
        ).read_text()
        self.assertIn("title = GlucoseComplicationData.readingTimeText(reading)", chart)

    def test_readme_describes_watch_face_push_delivery(self):
        readme = (WATCHFACE / "README.md").read_text()
        # The standalone sideload locked the Xiaomi picker three
        # times; the README must not send anyone down that route.
        self.assertIn("Watch Face Push", readme)
        self.assertIn("assets/default_watchface.apk", readme)
        self.assertNotIn("JugglucoNG-watchface.apk", readme)

    def test_watch_face_push_wiring(self):
        gradle = (ROOT / "Common/build.gradle").read_text()
        # The face is built per wear variant from the variant's
        # applicationId, validated, and bundled as the default face.
        self.assertIn("watchfacepush.glucose", (WATCHFACE / "build.sh").read_text())
        self.assertIn("validator-push-cli", gradle)
        self.assertIn("watchface/validator-token.sh", gradle)
        self.assertIn("default_watchface.apk", gradle)
        self.assertIn("TOKEN_XML_OUTPUT", gradle)
        self.assertIn(
            "default_wf_token", (WATCHFACE / "build.sh").read_text()
        )
        self.assertIn("androidx.wear.watchfacepush:watchfacepush", gradle)
        wear_manifest = (ROOT / "Common/src/wear/AndroidManifest.xml").read_text()
        self.assertIn("com.google.wear.permission.PUSH_WATCH_FACES", wear_manifest)
        self.assertIn(
            "com.google.android.wearable.marketplace."
            "DEFAULT_WATCHFACE_VALIDATION_TOKEN",
            wear_manifest,
        )
        self.assertIn("@string/default_wf_token", wear_manifest)
        self.assertIn("BundledWatchFaceReceiver", wear_manifest)
        receiver = (
            ROOT
            / "Common/src/wear/java/tk/glucodata/watchfacepush"
            / "BundledWatchFaceReceiver.kt"
        ).read_text()
        self.assertIn("ACTION_MY_PACKAGE_REPLACED", receiver)
        self.assertIn(".watchfacepush.glucose", receiver)
        # The receiver's bundled version must match the face package,
        # or updates would never (or always) push.
        manifest = parse(WATCHFACE / "AndroidManifest.xml")
        match = re.search(r"BUNDLED_FACE_VERSION_CODE = (\d+)", receiver)
        self.assertIsNotNone(match)
        self.assertEqual(
            match.group(1), manifest.get(f"{ANDROID}versionCode")
        )

    def test_chart_slot_renders_photo_image(self):
        face = parse(WATCHFACE / "res/raw/watchface.xml")
        slot = next(
            s for s in face.iter("ComplicationSlot") if s.get("slotId") == "9"
        )
        photo = next(
            c for c in slot.findall("Complication") if c.get("type") == "PHOTO_IMAGE"
        )
        self.assertIn(
            "[COMPLICATION.PHOTO_IMAGE]", ET.tostring(photo, encoding="unicode")
        )
        # The chart is hidden in ambient mode; the value is not.
        variant = slot.find("Variant")
        self.assertIsNotNone(variant)
        self.assertEqual(variant.get("mode"), "AMBIENT")
        self.assertEqual(variant.get("value"), "0")

    def test_geometry_stays_on_the_face(self):
        face = parse(WATCHFACE / "res/raw/watchface.xml")
        width, height = int(face.get("width")), int(face.get("height"))

        def check(elem, origin_x=0, origin_y=0):
            x, y = elem.get("x"), elem.get("y")
            w, h = elem.get("width"), elem.get("height")
            if None not in (x, y, w, h):
                self.assertGreaterEqual(origin_x + int(x), 0, elem.tag)
                self.assertGreaterEqual(origin_y + int(y), 0, elem.tag)
                self.assertLessEqual(origin_x + int(x) + int(w), width, elem.tag)
                self.assertLessEqual(origin_y + int(y) + int(h), height, elem.tag)
                origin_x, origin_y = origin_x + int(x), origin_y + int(y)
                if elem.tag == "DigitalClock":
                    # Full-face container; its children use face coords.
                    origin_x = origin_y = 0
            for child in elem:
                check(child, origin_x, origin_y)

        check(face.find("Scene"))

    def test_every_shipped_locale_has_the_strings(self):
        locales = parse(ROOT / "Common/src/main/res/xml/locales_config.xml")
        names = [loc.get(f"{ANDROID}name") for loc in locales]
        self.assertIn("sk", names)
        expected = None
        for name in names:
            if name == "en":
                directory = "values"
            elif name == "pt-BR":
                directory = "values-pt-rBR"
            else:
                directory = f"values-{name}"
            path = WATCHFACE / "res" / directory / "strings.xml"
            self.assertTrue(path.exists(), f"missing {directory}/strings.xml")
            strings = {
                s.get("name"): (s.text or "").strip()
                for s in parse(path).findall("string")
            }
            self.assertTrue(all(strings.values()), f"empty string in {directory}")
            if expected is None:
                expected = set(strings)
            self.assertEqual(set(strings), expected, directory)

    def test_bottom_slots_default_to_battery_and_steps_in_from_bezel(self):
        face = parse(WATCHFACE / "res/raw/watchface.xml")
        slots = {s.get("slotId"): s for s in face.iter("ComplicationSlot")}
        self.assertEqual(
            slots["3"].find("DefaultProviderPolicy").get("defaultSystemProvider"),
            "WATCH_BATTERY",
        )
        self.assertEqual(
            slots["4"].find("DefaultProviderPolicy").get("defaultSystemProvider"),
            "STEP_COUNT",
        )
        for slot_id in ("3", "4", "7", "8"):
            slot = slots[slot_id]
            x, y = int(slot.get("x")), int(slot.get("y"))
            w, h = int(slot.get("width")), int(slot.get("height"))
            for px in (x, x + w):
                for py in (y, y + h):
                    self.assertLessEqual((px - 225)**2 + (py - 225)**2, 225**2, slot_id)
            self.assertGreaterEqual(h, 46)
            if slot_id in ("3", "4"):
                self.assertGreaterEqual(w, 128)
                self.assertGreaterEqual(h, 66)
                chart_bottom = int(slots["9"].get("y")) + int(slots["9"].get("height"))
                self.assertGreater(chart_bottom - y, 0)
                self.assertLessEqual(chart_bottom - y, 14)
                self.assertGreaterEqual(y + h, 400)
                # Editor outlines stay inside the bezel too.
                for px in (x - 2, x + w + 2):
                    for py in (y - 2, y + h + 2):
                        self.assertLessEqual((px - 225)**2 + (py - 225)**2, 225**2, slot_id)
                self.assertIn("PHOTO_IMAGE", slot.get("supportedTypes"))
                image = slot.find("Complication[@type='PHOTO_IMAGE']/PartImage")
                self.assertEqual((image.get("width"), image.get("height")), (str(w), str(h)))
                self.assertEqual(image.find("Image").get("resource"), "[COMPLICATION.PHOTO_IMAGE]")
                self.assertIn("RANGED_VALUE", slot.get("supportedTypes"))
                self.assertIn("GOAL_PROGRESS", slot.get("supportedTypes"))
            else:
                self.assertEqual(slot.find("DefaultProviderPolicy").get("defaultSystemProvider"), "EMPTY")
                self.assertLess(y, int(slots["5"].get("y")))
                self.assertLessEqual(y + h, int(slots["5"].get("y")))
                self.assertLessEqual(w / h, 1.5)
                # The editor's visible outline must clear the time glyphs.
                self.assertTrue(x + w <= 140 or x >= 310)
                self.assertGreaterEqual(y, 70)
                self.assertTrue(x + w <= int(slots["6"].get("x")) or x >= int(slots["6"].get("x")) + int(slots["6"].get("width")))
        self.assertEqual(slots["6"].find("DefaultProviderPolicy").get("defaultSystemProvider"), "DAY_AND_DATE")
        self.assertNotIn("[DAY_OF_WEEK_S]", ET.tostring(face, encoding="unicode"))

    def test_wide_custom_slots_support_native_photo_small_image_and_multiline_text(self):
        face = parse(WATCHFACE / "res/raw/watchface.xml")
        slots = {s.get("slotId"): s for s in face.iter("ComplicationSlot")}
        for slot_id in ("3", "4"):
            slot = slots[slot_id]
            small = slot.find("Complication[@type='SMALL_IMAGE']/Condition")
            self.assertEqual(small.find("Expressions/Expression").text, "[COMPLICATION.IMAGE_STYLE] == 1")
            photo = small.find("Compare/PartImage")
            self.assertEqual((photo.get("x"), photo.get("y")), ("0", "0"))
            self.assertEqual((photo.get("width"), photo.get("height")), (slot.get("width"), slot.get("height")))
            icon = small.find("Default/PartImage")
            self.assertEqual((icon.get("x"), icon.get("y"), icon.get("width"), icon.get("height")), ("35", "4", "58", "58"))
            long_text = slot.find("Complication[@type='LONG_TEXT']/Condition/Default/PartText/Text")
            self.assertEqual(long_text.get("maxLines"), "3")
            self.assertEqual(long_text.get("isAutoSize"), "TRUE")
            self.assertEqual(long_text.find("Font").get("size"), "34")
            short_text = slot.find("Complication[@type='SHORT_TEXT']/Condition/Default/PartText/Text")
            self.assertIsNone(short_text.get("maxLines"))
            self.assertIsNone(short_text.get("isAutoSize"))

    def test_combined_journal_long_text_uses_native_image_only_for_exact_titles(self):
        face = parse(WATCHFACE / "res/raw/watchface.xml")
        slots = {s.get("slotId"): s for s in face.iter("ComplicationSlot")}
        for slot_id in ("3", "4"):
            slot = slots[slot_id]
            long_text = slot.find("Complication[@type='LONG_TEXT']/Condition")
            expression = long_text.find("Expressions/Expression[@name='combinedJournal']")
            self.assertEqual(expression.text, '([COMPLICATION.TITLE] == "IOB · eIOB" || [COMPLICATION.TITLE] == "IOB · eIOB · COB")')
            # Mutually exclusive even if the renderer activates every matching Compare.
            titled = long_text.find("Expressions/Expression[@name='hasTitle']")
            self.assertEqual(titled.text, '[COMPLICATION.TITLE] != "" && [COMPLICATION.TITLE] != "IOB · eIOB" && [COMPLICATION.TITLE] != "IOB · eIOB · COB"')
            self.assertEqual([x.get("expression") for x in long_text.findall("Compare")], ["combinedJournal", "hasTitle"])
            image = long_text.find("Compare[@expression='combinedJournal']/PartImage")
            self.assertEqual((image.get("x"), image.get("y"), image.get("width"), image.get("height")),
                             ("0", "0", slot.get("width"), slot.get("height")))
            self.assertEqual(image.find("Image").get("resource"), "[COMPLICATION.SMALL_IMAGE]")
            self.assertIsNotNone(long_text.find("Compare[@expression='hasTitle']/Group/PartText"))
            self.assertIsNotNone(long_text.find("Default/PartText"))
        for slot_id in ("7", "8"):
            self.assertIsNone(slots[slot_id].find(".//Expression[@name='combinedJournal']"))

    def test_slot_tap_bounds_do_not_overlap(self):
        face = parse(WATCHFACE / "res/raw/watchface.xml")
        slots = list(face.iter("ComplicationSlot"))
        rect = lambda s: tuple(int(s.get(k)) for k in ("x", "y", "width", "height"))
        def tap_rect(s):
            x, y, _, _ = rect(s)
            a, b, w, h = rect(s.find("BoundingBox"))
            return x + a, y + b, w, h

        def disjoint(first, second):
            x, y, w, h = first
            a, b, c, d = second
            return x+w <= a or a+c <= x or y+h <= b or b+d <= y

        for i, first in enumerate(slots):
            for second in slots[i+1:]:
                pair = {first.get("slotId"), second.get("slotId")}
                self.assertTrue(disjoint(tap_rect(first), tap_rect(second)),
                    f"slot tap areas {pair} must not overlap")
                if pair not in ({"9", "3"}, {"9", "4"}):
                    self.assertTrue(disjoint(rect(first), rect(second)),
                        f"only the lower chart shading can overlap visual slots, {pair}")

    def test_typography_is_static_ibm_plex_sans(self):
        for name in ("ibm_plex_sans_light", "ibm_plex_sans_bold"):
            font = WATCHFACE / "res" / "font" / f"{name}.ttf"
            self.assertTrue(font.exists(), f"missing {font}")
            # Static instance, not the variable font: no fvar table.
            self.assertNotIn(b"fvar", font.read_bytes()[:4096], name)
        face = parse(WATCHFACE / "res/raw/watchface.xml")
        families = {f.get("family") for f in face.iter("Font")}
        self.assertEqual(
            families, {"ibm_plex_sans_light", "ibm_plex_sans_bold"}
        )
        # The clock is Light and smaller than the Bold glucose value,
        # so the reading wins the glance.
        clock = next(face.iter("TimeText")).find("Font")
        self.assertEqual(clock.get("family"), "ibm_plex_sans_light")
        header = (ROOT / "Common/src/wear/java/tk/glucodata/glucosecomplication/BundledFaceValueDataSourceService.kt").read_text()
        self.assertIn("R.font.ibm_plex_sans_var", header)
        self.assertIn("bundledFaceTypeface(plex, 700)", header)
        self.assertIn("bundledFaceTypeface(plex, 300)", header)
        self.assertIn("Build.VERSION.SDK_INT >= Build.VERSION_CODES.P", header)

    def test_ambient_dims_value_and_arrow(self):
        face = parse(WATCHFACE / "res/raw/watchface.xml")
        slot = next(s for s in face.iter("ComplicationSlot") if s.get("slotId") == "5")
        photo = next(c for c in slot.findall("Complication") if c.get("type") == "PHOTO_IMAGE")
        variant = photo.find("PartImage/Variant")
        self.assertEqual(variant.get("mode"), "AMBIENT")
        self.assertLess(int(variant.get("value")), 255)
        self.assertGreater(int(variant.get("value")), 0)
        clock_variant = next(face.iter("TimeText")).find("Variant")
        self.assertLess(int(clock_variant.get("value")), 255)

    def test_cached_reading_caption_and_arrow_do_not_freeze_relative_age(self):
        data = (
            ROOT
            / "Common/src/wear/java/tk/glucodata/glucosecomplication"
            / "GlucoseComplicationData.kt"
        ).read_text()
        self.assertNotIn("reading_minutes_ago", data)
        self.assertNotIn("readingAgeMillis", data)
        self.assertIn("format(java.util.Date(at))", data)
        self.assertIn("TimeRange.before(Instant.ofEpochMilli(reading.timeMillis + Notify.glucosetimeout))", data)
        arrow = (
            ROOT
            / "Common/src/wear/java/tk/glucodata/glucosecomplication"
            / "ArrowValueDataSourceService.kt"
        ).read_text()
        # The text arrow follows the reading's rate, not its age, and
        # remains visible on faces that ignore optional images/titles.
        self.assertNotIn("readingAgeMillis", arrow)
        self.assertNotIn("readingTimeText", arrow)
        self.assertIn("text = reading.text + trendGlyph(reading.rate)", data)
        self.assertIn("ComplicationRenderer.valueWithArrowBitmap(", arrow)

    def test_build_script_agrees_with_manifest_and_gradle(self):
        manifest = parse(WATCHFACE / "AndroidManifest.xml")
        script = (WATCHFACE / "build.sh").read_text()

        def script_value(flag):
            match = re.search(rf"--{flag} (\S+)", script)
            self.assertIsNotNone(match, flag)
            return match.group(1)

        self.assertEqual(
            script_value("version-code"), manifest.get(f"{ANDROID}versionCode")
        )
        self.assertEqual(
            script_value("version-name"), manifest.get(f"{ANDROID}versionName")
        )
        sdk = manifest.find("uses-sdk")
        self.assertEqual(
            script_value("min-sdk-version"), sdk.get(f"{ANDROID}minSdkVersion")
        )
        self.assertEqual(
            script_value("target-sdk-version"),
            sdk.get(f"{ANDROID}targetSdkVersion"),
        )
        gradle = (ROOT / "Common/build.gradle").read_text()
        target = re.search(r"TARGETSDK\s*=\s*(\d+)", gradle).group(1)
        self.assertEqual(sdk.get(f"{ANDROID}targetSdkVersion"), target)


if __name__ == "__main__":
    unittest.main()
