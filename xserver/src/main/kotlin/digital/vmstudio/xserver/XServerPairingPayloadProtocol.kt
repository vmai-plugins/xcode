package digital.vmstudio.xserver

internal object XServerPairingPayloadProtocol {
    const val PROTOCOL = "xserver-v1"
    const val KIND = "pairing"

    fun normalizeHosts(hosts: List<String>): List<String> = hosts
        .map(String::trim)
        .filter(String::isNotBlank)
        .distinct()
        .take(8)
}
