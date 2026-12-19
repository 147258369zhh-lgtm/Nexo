package io.github.mangi.nexo.data.repository

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SubjectFileStoreTest {
    @Test fun payloadAcceptsMixedCaseAndRespectsTheBoundBeforeCopying() {
        val reference = "data:image/png;charset=utf-8;BaSe64,AQID"
        assertEquals("AQID", imagePayload(reference, 4))
        assertNull(imagePayload(reference, 3))
        assertNull(imagePayload("data:image/png;comment=base64,AQID", 4))
        assertNull(imagePayload("data:image/png,;base64,AQID", 20))
        assertNull(imagePayload("data:image/png;base64,", 4))
    }
}
