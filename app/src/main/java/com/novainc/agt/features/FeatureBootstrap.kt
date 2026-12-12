package com.novainc.agt.features

/**
 * The fresh node bootstrap: the signed spec bundled inside the APK.
 *
 * A fresh install mints a brand new device id, and every published
 * spec is addressed to one device id inside its signed envelope, so
 * no published spec can ever validate on a fresh node and the fetch
 * road has nothing addressed to it. Before this, a fresh node sat
 * on the compiled default shell forever. The bundled asset closes
 * that gap: it is the current shell spec signed by the main key
 * with the [FeatureGrammar.BOOTSTRAP_DEVICE_ID] sentinel in place
 * of a device id, verified here exactly like a network spec (size
 * cap, strict parse, hash over the canonical form, main key only
 * signature, full validation) before it may become the active
 * spec.
 *
 * Adoption is in memory only. The bootstrap spec is never written
 * to the feature cache and never raises the watermark, so the
 * first real spec published for this device replaces it at any
 * version through the normal fetch road. A cached spec always
 * wins over the bundle: the bundle is only the floor a fresh or
 * wiped node starts from.
 */
object FeatureBootstrap {

    /** The asset name inside the APK. */
    const val ASSET_NAME = "feature-bootstrap.json"

    /**
     * Verify and validate the bundled wrapper text
     * ({body, signature, sha256}, the cache wrapper shape).
     * Returns the validated spec, or null on any failure: a bad
     * bundle degrades to the compiled default shell, never to a
     * crash and never to an unverified spec. [validator] must be
     * built with allowBootstrapDeviceId true; a validator without
     * it rejects the sentinel envelope, which is exactly the
     * network and cache behaviour.
     */
    fun load(
        wrapperText: String,
        mainPublicKeyB64: String,
        validator: FeatureValidator
    ): ValidatedSpec? {
        return try {
            if (wrapperText.toByteArray(Charsets.UTF_8).size >
                FeatureGrammar.MAX_DOC_BYTES + MAX_WRAPPER_OVERHEAD_BYTES
            ) {
                return null
            }
            val wrapper = StrictJson.parseObject(wrapperText)
            val body = wrapper.get("body")?.takeIf { it.isJsonObject }
                ?.asJsonObject ?: return null
            val signature = wrapper.get("signature")?.takeIf {
                it.isJsonPrimitive && it.asJsonPrimitive.isString
            }?.asString ?: return null
            val sha = wrapper.get("sha256")?.takeIf {
                it.isJsonPrimitive && it.asJsonPrimitive.isString
            }?.asString ?: return null
            if (body.get("deviceId")?.takeIf {
                    it.isJsonPrimitive && it.asJsonPrimitive.isString
                }?.asString != FeatureGrammar.BOOTSTRAP_DEVICE_ID
            ) {
                return null
            }
            if (!FeatureVerifier.hashMatches(body, sha)) return null
            if (!FeatureVerifier.verifyMainOnly(
                    body, signature, mainPublicKeyB64
                )
            ) {
                return null
            }
            when (val outcome = validator.validate(
                body, FeatureValidator.Mode.RECOVERY
            )) {
                is FeatureValidator.Outcome.Accepted -> outcome.spec
                is FeatureValidator.Outcome.Rejected -> null
            }
        } catch (e: Exception) {
            null
        }
    }

    /** Signature, hash and wrapper keys ride beside the body, so
     * the wrapper cap is the document cap plus that fixed slack. */
    private const val MAX_WRAPPER_OVERHEAD_BYTES = 4096
}
