import java.security.MessageDigest

/** Build-input verification only; no downloads or writes to the pub/Gradle cache. */
class NonetWebRtcAndroidArtifact {
    final Properties pins = new Properties()

    NonetWebRtcAndroidArtifact(File properties) {
        properties.withInputStream { pins.load(it) }
        ['recipe.sha256', 'aar.sha256'].each { key ->
            if (!(pins[key] ==~ /[0-9a-f]{64}/)) {
                throw new IllegalStateException('Invalid WebRTC artifact pin: ' + key)
            }
        }
        if (!(pins['component'] ==~ /[^:]+:[^:]+:[^:]+/)) {
            throw new IllegalStateException('Invalid WebRTC component pin')
        }
    }

    void verifyRecipe(File recipe) {
        byte[] normalized = recipe.getText('UTF-8').replace('\r\n', '\n').getBytes('UTF-8')
        String actual = MessageDigest.getInstance('SHA-256').digest(normalized).encodeHex().toString()
        if (actual != pins['recipe.sha256']) {
            throw new IllegalStateException('Review the changed WebRTC Android build recipe')
        }
    }

    void verifyArtifact(File artifact, String component) {
        if (component != pins['component'] || !artifact.isFile()) {
            throw new IllegalStateException('Review the resolved WebRTC Android component')
        }
        def digest = MessageDigest.getInstance('SHA-256')
        // Stream the original AAR, not a transformed jar or an extracted copy.
        artifact.withInputStream { input ->
            byte[] buffer = new byte[8192]
            int size
            while ((size = input.read(buffer)) != -1) digest.update(buffer, 0, size)
        }
        if (digest.digest().encodeHex().toString() != pins['aar.sha256']) {
            throw new IllegalStateException('Resolved WebRTC AAR checksum does not match its reviewed pin')
        }
    }
}
