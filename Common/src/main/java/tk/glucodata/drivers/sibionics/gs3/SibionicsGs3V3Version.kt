package tk.glucodata.drivers.sibionics.gs3

enum class Generation { V2, V3 }

object SibionicsGs3V3Version {

    // SibionicsKit Protocol/SibionicsProtocolVersion.swift:31-48.
    fun generation(softwareRevision: String?): Generation =
        if (softwareRevision?.contains("_V3.", ignoreCase = true) == true) Generation.V3 else Generation.V2
}
