package dev.smsrelay.core

import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SecretsBlobTest {
    private fun identity(blob: org.json.JSONObject) = blob.getString("sig") to blob.getString("enc")

    @Test fun everyPairingAndUnpairingDrawsANewPhoneIdentity() {
        val blob = SecretsBlob.fresh()
        val cid = blob.getString("cid")
        val seen = mutableSetOf(identity(blob))
        // The same code twice too: the keys must not be known before the code is fixed.
        for (code in listOf("SR1.first", "SR1.first", null, "SR1.second")) {
            SecretsBlob.pair(blob, code)
            assertTrue("identity reused for $code", seen.add(identity(blob)))
            assertNotEquals(identity(blob).first, identity(blob).second)
        }
        assertEquals("the client id stays", cid, blob.getString("cid"))
        assertEquals("SR1.second", blob.getString("pairing"))
    }

    @Test fun theNewKeysAreUsableAndAnyBrokerTrialEnds() {
        val blob = SecretsBlob.fresh()
            .put("candidate", "SR1.trial").put("candidateDeadline", 1L).put("candidateCmd", "c")
        SecretsBlob.pair(blob, "  SR1.code \n")
        assertEquals("SR1.code", blob.getString("pairing"))
        for (k in listOf("candidate", "candidateDeadline", "candidateCmd")) assertFalse(k, blob.has(k))
        Ed25519PrivateKeyParameters(Envelope.b64d(blob.getString("sig")), 0).generatePublicKey()
        X25519PrivateKeyParameters(Envelope.b64d(blob.getString("enc")), 0).generatePublicKey()
        SecretsBlob.pair(blob, null)
        assertFalse(blob.has("pairing"))
    }
}
