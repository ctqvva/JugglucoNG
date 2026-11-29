package tk.glucodata.share.ican

object ICanHealthCloudConstants {

    const val BASE_URL = "https://rus.icancgm.com"

    const val APP_HOST_FIRST_PATH = "/ican/api/"

    const val AUTHORIZATION_BASIC =
        "Basic aWNhbi1oZWFsdGgtYW5kcm9pZDplOTFhOGM5YzViNGY0MGZhYTExMjYzZTdiYjdjYTBhNw=="

    const val VERSION_CODE = "30"
    const val VERSION_NAME = "01.16.01.02"

    const val CLIENT_ID = "ican-health-android"

    const val PLATFORM_TYPE = "1"

    const val COUNTRY = "RUS"
    const val LANG_CODE = "ru"

    fun timeZone(): String =
        (java.util.TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 3_600_000).toString()

    const val HEADER_SINO_AUTH = "Sino-Auth"
    const val HEADER_PLATFORM_TYPE = "platformType"
    const val HEADER_LANG_CODE = "langCode"
    const val HEADER_COUNTRY = "country"
    const val HEADER_VERSION_CODE = "versionCode"
    const val HEADER_VERSION_NAME = "versionName"
    const val HEADER_CLIENT_ID = "clientId"
    const val HEADER_AUTHORIZATION = "authorization"
    const val HEADER_TIME_ZONE = "timeZone"

    const val GET_RANDOM_STRING_ALPHABET =
        "ABCDEFGHJKMNPQRSTWXYZabcdefhijkmnprstwxyz2345678"

    const val RSA_PUBLIC_KEY =
        "-----BEGIN PUBLIC KEY-----\n" +
            "MIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEAimdiS7wHMpmFCw0j6Gc07TRchln/pp4m8kAe" +
            "DuI8HvRdDB0ul/ic8fJue7Ow8YTqCEPt2IKZZtTfBGsfQgQ/pFdlQrG31lgErRBVitOZxpbxB6t2O2pH0" +
            "WguI2sCYOKoOefPLjiTovMrbWQatZrTd3MeNELD7zY1WY8NLkQ5Ur+Je8q6XO+cGS1lbpfxCQvdLobhe" +
            "wy+9aRXsLb3Bcs0FQ4RdWweWRt0gj9akTvVlaTjgGq5/pTE3crfQXFxi8L9NPu8LKguYtLDuE/ffYSd" +
            "uWdowPIgJk/8w7RxAiwKARFGNSDpVCqsrFO9poQ56ZJqOxHg1gLGnJCcdj2uvbQp8QIDAQAB\n" +
            "-----END PUBLIC KEY-----"
}
