package io.github.mangi.nexo.agent.cloud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class CloudDownloadPolicyTest {
    @Test fun rejectsReservedAddressesBeforeDispatch() {
        for (host in listOf("[2001:db8::1]", "[2002:7f00:1::]", "198.51.100.20", "192.0.20.1", "100.64.0.1")) {
            val error = assertThrows(CloudApiException::class.java) {
                CloudMediaDownload.validatedPublicImageUrl("https://$host/media")
            }
            assertEquals("media_download_address_denied", error.code)
        }
        assertEquals("8.8.8.8", CloudMediaDownload.validatedPublicImageUrl("https://8.8.8.8/media").host)
    }
}
