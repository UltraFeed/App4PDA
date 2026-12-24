package io.github.ultrafeed.app4pda.data.digest

import java.io.IOException

internal class DigestContentException(message: String) : IOException(message) {
    private companion object {
        private const val serialVersionUID = 1L
    }
}
