package digital.vmstudio.xserver

import android.content.Context
import org.json.JSONObject

/** Compact X-Server QR payload. Secrets are included only after an explicit pairing action. */
internal object XServerPairingPayload {

    fun build(context: Context, hostCandidates: List<String>): String {
        val health = XServerHealthReader.read(context)
        val hosts = XServerPairingPayloadProtocol.normalizeHosts(hostCandidates)

        return JSONObject()
            .put("protocol", XServerPairingPayloadProtocol.PROTOCOL)
            .put("kind", XServerPairingPayloadProtocol.KIND)
            .put("nodeId", health.nodeId)
            .put("role", health.role)
            .put("deviceName", health.deviceName)
            .put("port", XServerControlServer.PORT)
            .put("hosts", hosts)
            .put("tlsFingerprint", XServerRuntimeService.lastTlsFingerprint(context))
            .put("deviceKeySha256", XServerIdentity.devicePublicKeySha256(context))
            .put("pairingToken", XServerIdentity.pairingToken(context))
            .toString()
    }
}
