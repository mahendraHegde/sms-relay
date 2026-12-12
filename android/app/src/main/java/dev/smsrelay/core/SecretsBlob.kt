package dev.smsrelay.core

import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.json.JSONObject
import java.security.SecureRandom

/**
 * Rules for the phone's secrets blob (stored encrypted by Secrets.kt), kept free of Android so they
 * can be tested. Fields: `sig` and `enc` (the phone's private keys), `cid` (MQTT client id),
 * `pairing`, and while a broker move is on trial `candidate`, `candidateDeadline`, `candidateCmd`.
 */
object SecretsBlob {
    /** A first start: a phone identity and a client id. */
    fun fresh(): JSONObject = newIdentity(JSONObject()).put("cid", "srp-" + Envelope.randomHex(8))

    /**
     * Pair with [code] (or unpair with null) under a new phone identity; any broker trial ends. Kept
     * across pairings, our public keys would be known in advance (announced to whoever's code was
     * pasted last), and someone who swaps the pasted code could search for reader keys whose
     * fingerprint collides with ours, about 2^40 work for the 80-bit fingerprint. Fresh keys are
     * drawn only after the code (with the reader keys in it) is fixed, which leaves a 2^80
     * second-preimage search.
     */
    fun pair(blob: JSONObject, code: String?): JSONObject {
        endTrial(blob)
        if (code == null) blob.remove("pairing") else blob.put("pairing", code.trim())
        return newIdentity(blob)
    }

    /** No broker on trial any more (committed, rolled back, or a new pairing). */
    fun endTrial(blob: JSONObject): JSONObject {
        blob.remove("candidate")
        blob.remove("candidateDeadline")
        blob.remove("candidateCmd")
        return blob
    }

    private fun newIdentity(blob: JSONObject): JSONObject {
        val rng = SecureRandom()
        return blob
            .put("sig", Envelope.b64e(Ed25519PrivateKeyParameters(rng).encoded))
            .put("enc", Envelope.b64e(X25519PrivateKeyParameters(rng).encoded))
    }
}
