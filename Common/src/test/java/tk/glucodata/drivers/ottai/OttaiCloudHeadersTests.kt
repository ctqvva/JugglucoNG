package tk.glucodata.drivers.ottai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.json.JSONObject

class OttaiCloudHeadersTests {

    @Test
    fun syaiPreparationBindSendsEpochMilliseconds() {
        val body = OttaiCloudClient.bindRequestBody(
            mac = "001122334455",
            deviceVersion = "V1.7",
            userId = "test-user",
            activeTimeMs = 1_796_515_200_125L,
            contract = OttaiCloudClient.BindContract.V3,
            apiBase = OttaiConstants.API_BASE_SYAI,
        )

        assertEquals(2, body.getInt("newBindType"))
        assertEquals(1_796_515_200_125L, body.getLong("activeTime"))
    }

    @Test
    fun syaiFinalBindSendsActivationInMilliseconds() {
        val body = OttaiCloudClient.syaiActivationBindBody("001122334455", "X1", 1_794_840_000_000L)
        assertEquals(1_794_840_000_000L, body.getLong("activeTime"))
        assertEquals(1, body.getInt("newBindType"))
        assertEquals("", body.getString("deviceInfo"))
        assertFalse(body.has("userId"))
    }

    @Test
    fun legacyBindKeepsProvenBodyShape() {
        val body = OttaiCloudClient.bindRequestBody(
            mac = "001122334455",
            deviceVersion = "V2.5.S2417.2",
            userId = "test-user",
            activeTimeMs = 1_796_515_200_125L,
            contract = OttaiCloudClient.BindContract.LEGACY,
            apiBase = OttaiConstants.API_BASE,
        )

        assertEquals("001122334455", body.getString("mac"))
        assertEquals("cgm", body.getString("deviceType"))
        assertEquals("test-user", body.getString("userId"))
        assertEquals(1_796_515_200_125L, body.getLong("activeTime"))
        assertFalse(body.has("patientId"))
        assertFalse(body.has("newBindType"))
    }

    @Test
    fun v3BindMatchesOfficialRecoveredShape() {
        // Official builder branch B (0x7aef88): {mac, deviceType:cgm, deviceVersion,
        // activeTime(seconds), userId, newBindType:2} — no patientId, no auth-field echo.
        val body = OttaiCloudClient.bindRequestBody(
            mac = "001122334455",
            deviceVersion = "E1.1.4(V1.7.S2530.1)",
            userId = "test-user",
            activeTimeMs = 1_796_515_200_125L,
            contract = OttaiCloudClient.BindContract.V3,
            apiBase = OttaiConstants.API_BASE,
        )

        assertEquals("cgm", body.getString("deviceType"))
        assertEquals("E1.1.4(V1.7.S2530.1)", body.getString("deviceVersion"))
        assertEquals("test-user", body.getString("userId"))
        assertEquals(1_796_515_200L, body.getLong("activeTime"))
        assertEquals(2, body.getInt("newBindType"))
        assertFalse(body.has("patientId"))
        assertFalse(body.has("sign"))
        assertFalse(body.has("colorBoxTailSn"))
        assertFalse(body.has("keyC"))
        assertFalse(body.has("boardType"))
    }

    @Test
    fun syaiExpiredRecoveryUsesKnownBindVersionWithoutAccountMembership() {
        assertEquals(
            OttaiCloudClient.SYAI_MATERIAL_BIND_DEVICE_VERSION,
            OttaiCloudClient.materialBindDeviceVersion(
                OttaiConstants.API_BASE_SYAI,
                null,
                OttaiCloudClient.BIZ_OUT_OF_PRODUCE_TIME,
            ),
        )
    }

    @Test
    fun globalExpiredRecoveryUsesKnownBindVersionWithoutAccountMembership() {
        assertEquals(
            OttaiCloudClient.GLOBAL_MATERIAL_BIND_DEVICE_VERSION,
            OttaiCloudClient.materialBindDeviceVersion(
                OttaiConstants.API_BASE_GLOBAL,
                null,
                OttaiCloudClient.BIZ_OUT_OF_PRODUCE_TIME,
            ),
        )
    }

    @Test
    fun expiredRecoveryFallbackIsNotUsedForOtherFailuresOrCn() {
        assertNull(
            OttaiCloudClient.materialBindDeviceVersion(
                OttaiConstants.API_BASE_SYAI,
                null,
                "AppDevice_AlreadyUsed",
            ),
        )
        assertNull(
            OttaiCloudClient.materialBindDeviceVersion(
                OttaiConstants.API_BASE_GLOBAL,
                null,
                "AppDevice_AlreadyUsed",
            ),
        )
        assertNull(
            OttaiCloudClient.materialBindDeviceVersion(
                OttaiConstants.API_BASE,
                null,
                OttaiCloudClient.BIZ_OUT_OF_PRODUCE_TIME,
            ),
        )
    }

    @Test
    fun selectedSensorVersionAlwaysWinsMaterialRecovery() {
        assertEquals(
            "vE1.2.3(V1.7.SH2542.1)",
            OttaiCloudClient.materialBindDeviceVersion(
                OttaiConstants.API_BASE_SYAI,
                " vE1.2.3(V1.7.SH2542.1) ",
                OttaiCloudClient.BIZ_OUT_OF_PRODUCE_TIME,
            ),
        )
    }

    @Test
    fun syaiWebAccountUsesGlobalMobileApi() {
        assertEquals(
            "https://api.syai.com",
            OttaiCloudClient.webBaseToMobile(OttaiConstants.WEB_BASE_SYAI),
        )
    }

    @Test
    fun legacySyaiMobileApiIsMigrated() {
        assertEquals(
            OttaiConstants.API_BASE_SYAI,
            OttaiRegistry.normalizeApiBase("https://ru.syai.com"),
        )
    }

    @Test
    fun nonSyaiApiBaseIsUnchanged() {
        assertEquals(
            OttaiConstants.API_BASE_GLOBAL,
            OttaiRegistry.normalizeApiBase(OttaiConstants.API_BASE_GLOBAL),
        )
    }

    @Test
    fun syaiGetUserIncludesRequiredDeviceIdentity() {
        val headers = OttaiCloudClient.webGetUserHeaders(
            webBase = "https://www.syai.com/api/cgm/web",
            ts = 123L,
            accessToken = "test-token",
        )

        assertEquals("cgm", headers["appName"])
        assertEquals("5", headers["versionCode"])
        assertEquals("8", headers["deviceId"])
        assertEquals("Bearer test-token", headers["Authorization"])
    }

    @Test
    fun syaiMobileProfileLookupUsesTheIdentityTheWebTokenWasIssuedTo() {
        // #857: the watch identity gets 401 "invalid appName or deviceId" for a web JWT.
        val web = OttaiCloudClient.webGetUserHeaders("https://www.syai.com/api/cgm/web", 123L, "t")
        val headers = OttaiCloudClient.syaiWebIdentityMobileHeaders(123L, "test-token")

        assertEquals("cgm", headers["appName"])
        assertEquals(web["deviceFingerprinting"], headers["deviceId"])
        assertEquals("test-token", headers["Authorization"])
        assertFalse(headers.containsKey("packageName"))
    }

    @Test
    fun profileSourceWithoutUsernameDoesNotHideOneThatHasIt() {
        val bare = org.json.JSONObject().put("email", "a@b.c")
        val named = org.json.JSONObject().put("userName", "u123")

        assertEquals(named, OttaiCloudClient.firstProfileWithUserName({ null }, { bare }, { named }))
        assertEquals(null, OttaiCloudClient.firstProfileWithUserName({ null }, { null }))
    }

    @Test
    fun usernameLessProfileLeavesTheLookupRetryable() {
        // A non-null profile is final in upgradeWebSession; only null lets its retry run.
        val bare = org.json.JSONObject().put("email", "a@b.c")

        assertEquals(null, OttaiCloudClient.firstProfileWithUserName({ null }, { bare }))
        assertEquals("account profile has no username", OttaiCloudClient.lastError)
    }

    @Test
    fun ottaiGetUserRetainsExistingDeviceIdentity() {
        val headers = OttaiCloudClient.webGetUserHeaders(
            webBase = "https://www.ottai.com/api/cgm/web",
            ts = 123L,
            accessToken = "test-token",
        )

        assertEquals("ottai-seas", headers["appName"])
        assertEquals("253201", headers["versionCode"])
        assertEquals("8", headers["deviceId"])
        assertEquals("Bearer test-token", headers["Authorization"])
    }

    @Test
    fun cnPhoneSessionUsesObservedPhoneIdentity() {
        val headers = OttaiCloudClient.cnPhoneHeaders(
            deviceId = "test-device",
            accessToken = "test-token",
            timestamp = 123L,
            traceId = "test-trace",
        )

        assertEquals("ottai_main", headers["applicationType"])
        assertEquals("ottai", headers["appName"])
        assertEquals("com.ottai.tag", headers["packageName"])
        assertEquals("263121", headers["versionCode"])
        assertEquals("1.55.0", headers["versionName"])
        assertEquals("ottai:a:test-device", headers["deviceId"])
        assertEquals("test-token", headers["Authorization"])
        assertEquals("PUT", OttaiCloudClient.TEMPORARY_MATERIAL_UNBIND_METHOD)
    }

    @Test
    fun sessionSignaturesRemainBoundToTheirIssuingIdentity() {
        val phone = OttaiCloudClient.signForProfile(
            OttaiRegistry.SessionProfile.CN_PHONE,
            "test-device",
            123L,
            "mac",
        )
        val watch = OttaiCloudClient.signForProfile(
            OttaiRegistry.SessionProfile.WATCH,
            "test-device",
            123L,
            "mac",
        )

        assertEquals("2eafe6b7007e1d80e323d2aa459bb873", phone)
        assertEquals("a622e50e56cf68097f7a54a319f59f1c", watch)
        assertFalse(phone == watch)
    }

    @Test
    fun globalPhoneSignsAsTheOttaiPhoneApp() {
        // Live Ottai global 2026-11-15: appName "ottai" passes the device/bind gate, "ottai-watch" does not.
        val globalPhone = OttaiCloudClient.signForProfile(
            OttaiRegistry.SessionProfile.GLOBAL_PHONE,
            "test-device",
            123L,
            "mac",
        )
        assertEquals("2eafe6b7007e1d80e323d2aa459bb873", globalPhone)
    }

    @Test
    fun onlyGlobalUsesTheGlobalPhoneProfileAndOlderGlobalTokensStayWatch() {
        val watch = OttaiRegistry.SessionProfile.WATCH
        val cnPhone = OttaiRegistry.SessionProfile.CN_PHONE
        val globalPhone = OttaiRegistry.SessionProfile.GLOBAL_PHONE
        assertEquals(globalPhone, OttaiCloudClient.profileFor(OttaiConstants.API_BASE_GLOBAL, globalPhone))
        assertEquals(watch, OttaiCloudClient.profileFor(OttaiConstants.API_BASE_GLOBAL, watch))
        assertEquals(watch, OttaiCloudClient.profileFor(OttaiConstants.API_BASE_GLOBAL, cnPhone))
        assertEquals(cnPhone, OttaiCloudClient.profileFor(OttaiConstants.API_BASE, cnPhone))
        assertEquals(watch, OttaiCloudClient.profileFor(OttaiConstants.API_BASE, globalPhone))
        assertEquals(watch, OttaiCloudClient.profileFor(OttaiConstants.API_BASE_SYAI, globalPhone))
    }

    @Test
    fun cgmAuthVerifyUsesRecoveredMd5Signer() {
        // CONFIRMED from live Frida capture and caller disassembly:
        // appName + deviceId + mac + paramStr + shaInfo + timestamp_ms + SEED.
        // See AGENTS/docs/protocols/ottai/cgmauth-sign-formula.md
        assertEquals(
            "f400087fa9b5e142bd8553630e3a5c0f",
            OttaiCloudClient.cgmAuthVerifySign(
                profile = OttaiRegistry.SessionProfile.CN_PHONE,
                deviceId = "n:b143d5c5-53b4-3ae0-880f-10320c96b111",
                timestampMillis = 1_787_444_389_880L,
                mac = "6CA04230E260",
                paramStr = "d300030078dbfd00c837d1a611a21c5ad81a932022be36a4bc5e13e8b35446edd69568bfcc23f45172966df4e1c9d28488a08066c891f2ef5f44902f872950b9134b3772",
                shaInfo = "0000000000000000000000000000000000000000000000000000000000000000",
            )
        )
    }

    @Test
    fun cgmAuthHeaderTimestampUsesSignerMilliseconds() {
        val timestampMillis = 1_234_567_890L
        val headers = OttaiCloudClient.cnPhoneHeaders(
            deviceId = "test-device",
            accessToken = "test-token",
            timestamp = timestampMillis,
            traceId = "test-trace",
        )
        assertEquals(timestampMillis.toString(), headers["timestamp"])
    }

    @Test
    fun cgmAuthVerifyUsesSignBodyField() {
        val body = OttaiCloudClient.cgmAuthVerifyRequestBody(
            mac = "18690ADED9B3",
            paramStr = "01ab",
            shaInfo = "aabb",
            sign = "signed",
            timestampMillis = 1_234_567_890L,
        )

        assertEquals("18690ADED9B3", body.getString("mac"))
        assertEquals("01AB", body.getString("paramStr"))
        assertEquals("AABB", body.getString("shaInfo"))
        assertEquals("signed", body.getString("sign"))
        assertEquals("1234567890", body.getString("timestamp"))
        assertFalse(body.has("signature"))
    }

    @Test
    fun legacyOrUnknownSessionProfileStaysOnWatchIdentity() {
        assertEquals(OttaiRegistry.SessionProfile.WATCH, OttaiRegistry.parseSessionProfile(null))
        assertEquals(OttaiRegistry.SessionProfile.WATCH, OttaiRegistry.parseSessionProfile("unknown"))
        assertEquals(
            OttaiRegistry.SessionProfile.CN_PHONE,
            OttaiRegistry.parseSessionProfile(OttaiRegistry.SessionProfile.CN_PHONE.name),
        )
    }

    @Test
    fun cnHeaderUsesOfficialIdentitySuffixAndRejectsBuildId() {
        val official = "A1B2C3D4E5F6G7H8J9K0LMNOPQRSTUVW"
        val native = "n:8d4b44d5-df3a-3421-8866-9ade268285b2"
        assertEquals("g:$official", OttaiRegistry.cnHeaderDeviceId(" $official ", "legacy"))
        assertEquals("g:$official", OttaiRegistry.cnHeaderDeviceId("g:$official", "legacy"))
        assertEquals(native, OttaiRegistry.cnHeaderDeviceId(native, "legacy"))
        assertEquals(native, OttaiRegistry.cnHeaderDeviceId("ottai:a:$native", "legacy"))
        assertEquals("legacy", OttaiRegistry.cnHeaderDeviceId("CP41.260731.005.B1", "legacy"))
        assertEquals("legacy", OttaiRegistry.cnHeaderDeviceId("1234567890abcdef", "legacy"))
        assertEquals("legacy", OttaiRegistry.cnHeaderDeviceId("", "legacy"))
        assertEquals("legacy", OttaiRegistry.cnHeaderDeviceId(null, "legacy"))
    }

    @Test
    fun cnNativeDeviceIdMatchesOfficialUuidDerivation() {
        assertEquals(
            "8d4b44d5-df3a-3421-8866-9ade268285b2",
            OttaiRegistry.nativeCnDeviceId(
                androidId = "android-id",
                board = "board",
                brand = "brand",
                device = "device",
                model = "model",
                product = "product",
            ),
        )
        assertNull(
            OttaiRegistry.nativeCnDeviceId(
                androidId = "9774d56d682e549c",
                board = "board",
                brand = "brand",
                device = "device",
                model = "model",
                product = "product",
            ),
        )
    }

    @Test
    fun temporaryBindTimeIsNeverUsedAsHistoricalStart() {
        val temporary = deviceResponse(activeTime = 999_999L)

        assertEquals(
            123_000L,
            OttaiCloudClient.sanitizeTemporaryBindResponse(temporary, 123_000L).activeTime,
        )
        assertEquals(
            0L,
            OttaiCloudClient.sanitizeTemporaryBindResponse(temporary, 0L).activeTime,
        )
        assertFalse(
            OttaiCloudClient.sanitizeTemporaryBindResponse(temporary, 0L).activeTime == temporary.activeTime,
        )
    }

    @Test
    fun activeAuthIsOfferedOnCnPhoneSyaiAndGlobalOnly() {
        val phone = OttaiRegistry.SessionProfile.CN_PHONE
        val watch = OttaiRegistry.SessionProfile.WATCH
        assertTrue(OttaiCloudClient.supportsActiveAuth(OttaiConstants.API_BASE, phone))
        assertFalse(OttaiCloudClient.supportsActiveAuth(OttaiConstants.API_BASE, watch))
        assertTrue(OttaiCloudClient.supportsActiveAuth(OttaiConstants.API_BASE_SYAI, watch))
        assertFalse(OttaiCloudClient.supportsActiveAuth(OttaiConstants.API_BASE_GLOBAL, watch))
        assertTrue(OttaiCloudClient.supportsActiveAuth(OttaiConstants.API_BASE_GLOBAL, OttaiRegistry.SessionProfile.GLOBAL_PHONE))
        assertFalse(OttaiCloudClient.supportsActiveAuth("https://example.invalid", watch))
    }

    @Test
    fun syaiRetiredV2RouteFallsBackToV3() {
        // Live Syai 2026-10-12: GET validateDeviceByMacV2 -> Spring 404 with no business code.
        val retired = OttaiCloudClient.CloudFailure("http=404 biz=", "", 404)
        val watch = OttaiRegistry.SessionProfile.WATCH
        assertTrue(OttaiCloudClient.shouldValidateViaV3(OttaiConstants.API_BASE_SYAI, watch, retired))
        assertFalse(OttaiCloudClient.shouldValidateViaV3(OttaiConstants.API_BASE_GLOBAL, watch, retired))
        assertTrue(OttaiCloudClient.shouldValidateViaV3(OttaiConstants.API_BASE_GLOBAL, OttaiRegistry.SessionProfile.GLOBAL_PHONE, retired))
    }

    @Test
    fun globalRetiredV2RouteFallsBackToV3() {
        // Live Ottai global 2026-11-15, signed in: GET validateDeviceByMacV2 -> 500 NET_SECURITY_SYSTEM_ERROR.
        val retired = OttaiCloudClient.CloudFailure(
            "http=500 biz=NET_SECURITY_SYSTEM_ERROR System Error",
            OttaiCloudClient.BIZ_NET_SECURITY_SYSTEM_ERROR,
            500,
        )
        val watch = OttaiRegistry.SessionProfile.WATCH
        assertTrue(OttaiCloudClient.shouldValidateViaV3(OttaiConstants.API_BASE_GLOBAL, watch, retired))
        // Syai still routes its own errors; a 500 there is a real fault, not a retired route.
        assertFalse(OttaiCloudClient.shouldValidateViaV3(OttaiConstants.API_BASE_SYAI, watch, retired))
        assertFalse(
            OttaiCloudClient.shouldValidateViaV3(
                OttaiConstants.API_BASE_GLOBAL,
                watch,
                OttaiCloudClient.CloudFailure("http=500 biz=", "", 500),
            ),
        )
    }

    @Test
    fun cnUpgradeVersionStillFallsBackToV3OnlyForThePhoneSession() {
        val upgrade = OttaiCloudClient.CloudFailure(
            "http=200 biz=AppDevice_Upgrade_Version",
            OttaiCloudClient.BIZ_UPGRADE_VERSION,
            200,
        )
        assertTrue(
            OttaiCloudClient.shouldValidateViaV3(
                OttaiConstants.API_BASE,
                OttaiRegistry.SessionProfile.CN_PHONE,
                upgrade,
            ),
        )
        assertFalse(
            OttaiCloudClient.shouldValidateViaV3(
                OttaiConstants.API_BASE,
                OttaiRegistry.SessionProfile.WATCH,
                upgrade,
            ),
        )
    }

    @Test
    fun otherV2FailuresDoNotReachV3() {
        val watch = OttaiRegistry.SessionProfile.WATCH
        val syai = OttaiConstants.API_BASE_SYAI
        assertFalse(OttaiCloudClient.shouldValidateViaV3(syai, watch, null))
        assertFalse(
            OttaiCloudClient.shouldValidateViaV3(
                syai,
                watch,
                OttaiCloudClient.CloudFailure("http=401 biz=AuthFailed_TokenInvalid", OttaiCloudClient.BIZ_TOKEN_INVALID, 401),
            ),
        )
        assertFalse(
            OttaiCloudClient.shouldValidateViaV3(
                syai,
                watch,
                OttaiCloudClient.CloudFailure("http=200 biz=AppUser_AlreadyBinding", OttaiCloudClient.BIZ_ALREADY_BINDING, 200),
            ),
        )
        assertFalse(OttaiCloudClient.shouldValidateViaV3(syai, watch, OttaiCloudClient.CloudFailure("network: timeout")))
    }

    @Test
    fun globalPhoneSessionUses1535PhoneIdentityWithoutCnForwarding() {
        val headers = OttaiCloudClient.globalPhoneHeaders(
            deviceId = "test-device",
            accessToken = "test-token",
            timestamp = 123L,
            traceId = "test-trace",
            deviceModel = "Pixel 8 Pro",
            locale = java.util.Locale.ENGLISH,
            timeZone = java.util.TimeZone.getTimeZone("UTC"),
        )
        assertEquals("ottai", headers["appName"])
        assertEquals("com.ottai.seas", headers["packageName"])
        assertEquals("1.53.5", headers["versionName"])
        assertEquals("264626", headers["versionCode"])
        assertEquals("Android", headers["ua"])
        assertEquals("Pixel 8 Pro", headers["deviceModel"])
        assertEquals("ottai:a:test-device", headers["deviceId"])
        assertEquals("en", headers["language"])
        assertEquals("GB", headers["country"])
        assertEquals("GB", headers["region"])
        assertEquals("mmol_L", headers["unit"])
        assertEquals("test-token", headers["Authorization"])
        assertFalse(headers.keys.any { it.startsWith("X-Forwarded", true) })

        val anonymous = OttaiCloudClient.globalPhoneHeaders(
            deviceId = "test-device",
            accessToken = "",
            timestamp = 123L,
            traceId = "test-trace",
            deviceModel = "Pixel 8 Pro",
            locale = java.util.Locale.UK,
            timeZone = java.util.TimeZone.getTimeZone("UTC"),
        )
        assertFalse(anonymous.containsKey("Authorization"))
    }

    @Test
    fun diagnosticCodeSanitizerKeepsBoundedMachineCodesAndDropsFreeText() {
        assertEquals("AppDevice_Upgrade_Version", OttaiCloudClient.sanitizeDiagnosticCode("AppDevice_Upgrade_Version"))
        assertEquals("40001", OttaiCloudClient.sanitizeDiagnosticCode("40001"))
        assertEquals("-1", OttaiCloudClient.sanitizeDiagnosticCode("-1"))
        assertEquals("", OttaiCloudClient.sanitizeDiagnosticCode(""))
        assertEquals("", OttaiCloudClient.sanitizeDiagnosticCode("Error with spaces"))
        assertEquals("", OttaiCloudClient.sanitizeDiagnosticCode("Error\nsecret-token"))
        assertEquals("", OttaiCloudClient.sanitizeDiagnosticCode("https://seas.ottai.com/private"))
        assertEquals("", OttaiCloudClient.sanitizeDiagnosticCode("a".repeat(97)))
    }

    private fun deviceResponse(activeTime: Long) = OttaiCloudClient.DeviceResp(
        mac = "001122334455",
        keyA = "key",
        method = "method",
        coefficient = "coefficient",
        produceTime = 0L,
        methodUpdateTime = 0L,
        coeffUpdateTime = 0L,
        activeTime = activeTime,
        activeExpireTime = 0L,
        preheatPeriodTime = 0L,
        retainTime = 0L,
        deviceVersion = "V2.5.S2417.2",
        deviceId = 1,
    )
}
