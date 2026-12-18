package digital.vmstudio.code.core.connectors.drive

import org.junit.Assert.*
import org.junit.Test

class DriveCollectionTest {
    @Test fun folderAndGlobalSearchHaveDifferentScope() {
        assertTrue(DriveCollection.FILES.query(null, "").contains("'root' in parents"))
        assertFalse(DriveCollection.FILES.query(null, "app").contains("parents"))
        assertEquals("trashed = false and 'abc' in parents and name contains 'a\\'b\\\\c'",
            DriveCollection.STARRED.query("abc", "a'b\\c"))
    }

    @Test fun filterRemainsActiveAcrossSearch() {
        assertTrue(DriveCollection.STARRED.query(null, "plan").contains("starred = true"))
        assertTrue(DriveCollection.SHEETS.query(null, "plan").contains("apps.spreadsheet"))
        assertTrue(DriveCollection.DOCS.query(null, "plan").contains("apps.document"))
    }
}
