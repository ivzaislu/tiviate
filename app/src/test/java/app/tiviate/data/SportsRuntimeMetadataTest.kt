package app.tiviate.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.tiviate.core.sports.Side
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SportsRuntimeMetadataTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private fun side(id: String, name: String) = Side(id, name, name, emptyList(), null, false)

    @Test fun bundledSqliteContainsOnlyReviewedRows() {
        val data = SportsRuntimeMetadata.readAsset(context)
        assertEquals(54, data.names.size)
        assertEquals(19, data.aliasCount)
        assertEquals("Реал Сосьедад", data.names["89"]?.ru)
        assertEquals("Ukraine U21", data.names["4207"]?.en)
        val braga = side("2994", "SC Braga")
        assertTrue("Sporting Clube de Braga" in SportsRuntimeMetadata.aliases(data, "soccer/por.1", braga))
        assertTrue("Sporting Clube de Braga" in SportsRuntimeMetadata.aliases(data, "soccer/uefa.europa", braga))
        assertTrue(SportsRuntimeMetadata.aliases(data, "soccer/esp.1", braga).isEmpty())
        assertTrue(SportsRuntimeMetadata.aliases(data, "soccer/matchtv.pol.1", braga).isEmpty())
        assertTrue(SportsRuntimeMetadata.aliases(data, "soccer/por.1", braga.copy(id = "matchtv:2994")).isEmpty())
        assertTrue(SportsRuntimeMetadata.aliases(data, "soccer/por.1", braga.copy(name = "Different team")).isEmpty())
        assertTrue(SportsRuntimeMetadata.aliases(data, "soccer/por.w.1", braga).isEmpty())
    }

    @Test fun invalidDatabaseIsRejected() {
        val file = java.io.File.createTempFile("invalid-sports", ".db", context.cacheDir)
        try {
            file.writeBytes(ByteArray(1024))
            assertTrue(runCatching { SportsRuntimeMetadata.read(file) }.isFailure)
        } finally { file.delete() }
    }
}
