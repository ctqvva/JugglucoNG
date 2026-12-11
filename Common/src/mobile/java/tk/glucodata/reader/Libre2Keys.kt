package tk.glucodata.reader

/**
 * From freestyle-keys (0BSD; its authors claim no copyright in these protocol constants).
 * Each key is split into low and high 64 bits.
 */
internal object Libre2Keys {
    val authorizationEncryptionKey: Pair<Long, Long> = 0x7961F891197B52A1uL.toLong() to 0x360C0E171551821DuL.toLong()
    val authorizationMacKey: Pair<Long, Long> = 0x622DB2E0DB8C60D4uL.toLong() to 0x738F004CD1A80D16uL.toLong()
    val sessionEncryptionKey: Pair<Long, Long> = 0x164C2AB057F92EFDuL.toLong() to 0x9D42333D9DDD20A7uL.toLong()
    val sessionMacKey: Pair<Long, Long> = 0x379DE50FA97A7BA0uL.toLong() to 0x12B0D868D117D7C8uL.toLong()
}
