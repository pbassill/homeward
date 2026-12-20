package io.github.pbassill.homeward.store

import io.github.pbassill.homeward.SoftwareVault
import io.github.pbassill.homeward.contract.StoreArea
import io.github.pbassill.homeward.contract.fakes.FakeProblems
import io.github.pbassill.homeward.core.protocol.StatusProblem
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.serializer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class FileStoresTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val vault = SoftwareVault()
    private val problems = FakeProblems()
    private val deviceDir by lazy { File(folder.root, "device") }
    private val privateDir by lazy { File(folder.root, "private") }

    private fun stores() = FileStores(deviceDir, privateDir, vault, problems)
    private fun FileStores.text(area: StoreArea) = open("test-${area.name.lowercase()}", area, String.serializer(), "nothing")

    @Test
    fun `device values are readable before the first unlock and private ones are not`() = runBlocking {
        val first = stores().apply { unlock() }
        assertTrue(first.text(StoreArea.DEVICE).update { "relay" })
        assertTrue(first.text(StoreArea.PRIVATE).update { "family key" })

        val locked = stores()
        assertEquals("relay", locked.text(StoreArea.DEVICE).value.value)
        val private = locked.text(StoreArea.PRIVATE)
        assertEquals("nothing", private.value.value)
        assertFalse(private.ready.value)
        assertTrue(runCatching { private.update { "lost" } }.exceptionOrNull() is IllegalStateException)

        assertTrue(locked.unlock())
        assertEquals("family key", private.value.value)
        assertTrue(private.ready.value)
    }

    @Test
    fun `private files cannot be read without the keystore`() = runBlocking {
        stores().apply { unlock() }.text(StoreArea.PRIVATE).update { "family key" }
        assertTrue(privateDir.listFiles().orEmpty().none { "family key" in it.readText(Charsets.ISO_8859_1) })
    }

    @Test
    fun `a keystore that fails for a moment costs nothing`() = runBlocking {
        stores().apply { unlock() }.text(StoreArea.PRIVATE).update { "family key" }
        val again = stores()
        val private = again.text(StoreArea.PRIVATE)
        vault.broken = true
        assertFalse(again.unlock())
        assertTrue(StatusProblem.KEYS_UNAVAILABLE in problems.current.value)
        vault.broken = false
        assertTrue(again.unlock())
        assertEquals("family key", private.value.value)
    }

    @Test
    fun `falls back to the last good copy and then to the default`() = runBlocking {
        val store = stores().text(StoreArea.DEVICE)
        store.update { "first" }
        store.update { "second" }
        val file = deviceDir.listFiles().orEmpty().single { it.name.endsWith(".store") }
        file.writeText("rubbish")
        assertEquals("first", stores().text(StoreArea.DEVICE).value.value)
        assertFalse(StatusProblem.STORAGE_DAMAGED in problems.current.value)
        deviceDir.listFiles().orEmpty().forEach { it.writeText("rubbish") }
        assertEquals("nothing", stores().text(StoreArea.DEVICE).value.value)
        assertTrue(StatusProblem.STORAGE_DAMAGED in problems.current.value)
    }

    @Test
    fun `keeps the new value in memory when it cannot be saved`() = runBlocking {
        deviceDir.writeText("")
        val store = stores().text(StoreArea.DEVICE)
        assertFalse(store.update { "new" })
        assertEquals("new", store.value.value)
        assertTrue(StatusProblem.STORAGE_LOW in problems.current.value)
    }

    @Test
    fun `can be used again after everything is erased`() = runBlocking {
        val stores = stores().apply { unlock() }
        stores.text(StoreArea.PRIVATE).update { "old family" }
        assertTrue(stores.eraseAll())
        vault.deleteAll()
        assertTrue(stores.unlock())
        assertEquals("nothing", stores.text(StoreArea.PRIVATE).value.value)
        stores.text(StoreArea.PRIVATE).update { "new family" }
        val restarted = stores().apply { unlock() }
        assertEquals("new family", restarted.text(StoreArea.PRIVATE).value.value)
        assertTrue(problems.current.value.isEmpty())
    }
}
