package dev.jdtech.jellyfin.database

import dev.jdtech.jellyfin.application.profiles.service.HouseholdMigratingStore

import dev.jdtech.jellyfin.device.HouseholdAndroidKeyVault

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.jdtech.jellyfin.application.profiles.service.HouseholdProfileService
import dev.jdtech.jellyfin.domain.profiles.model.*
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import android.system.Os
import java.io.RandomAccessFile
import java.security.KeyStore
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class HouseholdMigrationInstrumentedTest {
    @Test fun explicitMigrationPreservesLegacyAndRevocationKeepsCurrentLocalState()=runBlocking {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        fun id()=UUID.randomUUID().toString()
        val pair=id();val local=id();val peer=id()
        val replacement=id()
        val logical=HouseholdSyncKey(id(),id())
        val media=HouseholdMediaKey("local-document","a".repeat(64))
        val binding=HouseholdLocalBinding(logical,local,media)
        val ledger=HouseholdPeerState(pair,local,peer,setOf(logical),setOf(logical.profileId))
        val root=File(context.noBackupFilesDir,"ci-migration-"+pair)
        val legacy=File(root,"profiles.json")
        val marker=File(root,"paired-active-v1")
        val wire=ByteArray(32){it.toByte()}
        val state=HouseholdProfiles(profiles=listOf(HouseholdProfile(local,"Local")),activeId=local,
            viewing=listOf(HouseholdViewingState(local,media,positionMs=12345,favorite=true)))
        val vault=HouseholdAndroidKeyVault(context)
        suspend fun rejects(block:suspend()->Unit) {
            var rejected=false
            try{block()}catch(_:Exception){rejected=true}
            assertTrue(rejected)
        }
        try {
            val store=HouseholdMigratingStore(FileHouseholdProfileStore(File(root,"profiles.json")),{HouseholdAndroidKeyVault(context)},root)
            store.update{state}
            val old=legacy.readBytes()
            rejects{store.activateConfirmed(ledger,listOf(binding),wire,false)}
            assertFalse(marker.exists())
            assertArrayEquals(old,legacy.readBytes())
            store.activateConfirmed(ledger,listOf(binding),wire,true)
            assertEquals(state,store.read())
            assertTrue(marker.isFile)
            HouseholdProfileService(store).recordPlayback(local,media,34567,false)
            assertArrayEquals(old,legacy.readBytes())
            val restarted=HouseholdMigratingStore(FileHouseholdProfileStore(File(root,"profiles.json")),{HouseholdAndroidKeyVault(context)},root)
            assertEquals(34567L,restarted.read().viewing.single().positionMs)
            rejects{restarted.activateConfirmed(ledger,listOf(binding),wire,true)}
            restarted.revokeNetwork(true)
            rejects{vault.open(pair,local,peer).close()}
            val revoked=HouseholdMigratingStore(FileHouseholdProfileStore(File(root,"profiles.json")),{HouseholdAndroidKeyVault(context)},root)
            assertTrue(revoked.read().viewing.single().favorite)
            HouseholdProfileService(revoked).recordPlayback(local,media,45678,false)
            assertEquals(45678L,revoked.read().viewing.single().positionMs)
            assertArrayEquals(old,legacy.readBytes())
            val previousArchive=File(root,"paired-"+pair+".enc")
            val previousBytes=previousArchive.readBytes()
            val current=revoked.read()
            val newLedger=ledger.copy(pairingId=replacement)
            rejects{revoked.activateConfirmed(newLedger,listOf(binding),wire,false)}
            revoked.activateConfirmed(newLedger,listOf(binding),ByteArray(32){(it+32).toByte()},true)
            assertEquals(current,revoked.read())
            assertArrayEquals(previousBytes,previousArchive.readBytes())
            rejects{vault.openWire(pair,local,peer)}
            val repaired=HouseholdMigratingStore(FileHouseholdProfileStore(legacy),{HouseholdAndroidKeyVault(context)},root)
            assertEquals(current,repaired.read())
            assertEquals(HouseholdMigratingStore.PairingState.ACTIVE,repaired.syncStatus().state)
            // A corrupt committed marker must not silently restore the old 12345 ms.
            marker.writeText("invalid")
            rejects{HouseholdMigratingStore(FileHouseholdProfileStore(File(root,"profiles.json")),{HouseholdAndroidKeyVault(context)},root).read()}
            assertArrayEquals(old,legacy.readBytes())
        }finally{
            for(identity in listOf(pair,replacement)){
                vault.destroyRevoked(identity)
                val alias="erkvision.household.wrap.v2.disk."+identity
                val ks=KeyStore.getInstance("AndroidKeyStore").apply{load(null)}
                if(ks.containsAlias(alias))ks.deleteEntry(alias)
                File(context.noBackupFilesDir,"household-pair-keys/"+alias+".enc").delete()
            }
            root.deleteRecursively();wire.fill(0)
        }
    }

    @Test fun invalidMarkerCannotSelectLegacyOrForeignArchive()=runBlocking {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val root=File(context.noBackupFilesDir,"ci-marker-"+UUID.randomUUID())
        val legacy=File(root,"profiles.json")
        val marker=File(root,"paired-active-v1")
        val foreign=File(root,"foreign-marker")
        val local=UUID.randomUUID().toString()
        val state=HouseholdProfiles(profiles=listOf(HouseholdProfile(local,"Local")),activeId=local)
        var vaultOpened=false
        fun adapter()=HouseholdMigratingStore(FileHouseholdProfileStore(legacy),
            {vaultOpened=true;error("Invalid marker must not open vault")},root)
        suspend fun reject() {
            val store=adapter()
            assertTrue(runCatching{store.read()}.isFailure)
            assertTrue(runCatching{store.update{HouseholdProfiles()}}.isFailure)
            assertFalse(vaultOpened)
        }
        try {
            adapter().update{state}
            val before=legacy.readBytes()
            val identity=List(3){UUID.randomUUID().toString()}.joinToString("\n",postfix="\n")
            foreign.writeText(identity)
            Files.createSymbolicLink(marker.toPath(),foreign.toPath())
            reject()
            assertTrue(Files.isSymbolicLink(marker.toPath()))
            assertEquals(identity,foreign.readText())
            Files.delete(marker.toPath())
            Files.createSymbolicLink(marker.toPath(),File(root,"absent").toPath())
            reject()
            assertTrue(Files.isSymbolicLink(marker.toPath()))
            Files.delete(marker.toPath())
            assertTrue(marker.mkdir())
            reject()
            assertTrue(marker.delete())
            marker.writeText("invalid")
            reject()
            assertEquals("invalid",marker.readText())
            assertArrayEquals(before,legacy.readBytes())
            assertTrue(marker.delete())
            assertEquals(state,adapter().read())
        }finally{root.deleteRecursively()}
    }

    @Test fun actualLegacySnapshotRejectsMalformedBytesAndOversizedFile()=runBlocking {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val root=File(context.noBackupFilesDir,"ci-legacy-"+UUID.randomUUID())
        val file=File(root,"profiles.json")
        try {
            val store=FileHouseholdProfileStore(file)
            val id=UUID.randomUUID().toString()
            val state=HouseholdProfiles(profiles=listOf(HouseholdProfile(id,"ZZZZ")),activeId=id)
            store.update{state}
            assertEquals(state,FileHouseholdProfileStore(file).read())
            val bytes=file.readBytes()
            val offset=bytes.decodeToString().indexOf("ZZZZ")
            assertTrue(offset>=0)
            bytes[offset]=0xc0.toByte()
            file.writeBytes(bytes)
            assertTrue(runCatching{store.read()}.isFailure)
            assertTrue(runCatching{store.update{HouseholdProfiles()}}.isFailure)
            assertArrayEquals(bytes,file.readBytes())
            RandomAccessFile(file,"rw").use{it.setLength(16L*1024*1024+1)}
            assertTrue(runCatching{store.read()}.isFailure)
            assertTrue(runCatching{store.update{HouseholdProfiles()}}.isFailure)
            assertEquals(16L*1024*1024+1,file.length())
        }finally{root.deleteRecursively()}
    }

    @Test fun actualUnchangedCheckpointRetainsInodeAndChangedPositionReplacesSnapshot()=runBlocking {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val root=File(context.noBackupFilesDir,"ci-noop-"+UUID.randomUUID())
        val file=File(root,"profiles.json")
        try {
            val store=FileHouseholdProfileStore(file)
            val id=UUID.randomUUID().toString()
            val media=HouseholdMediaKey("local-document","a".repeat(64))
            val service=HouseholdProfileService(store) { id }
            service.create("Local")
            service.recordPlayback(id,media,1234,false,"Movie.mp4")
            service.setFavorite(id,media,true)
            service.setReopenAllowed(id,media,true)
            file.appendText("\n")
            Files.setLastModifiedTime(file.toPath(),FileTime.fromMillis(1234567890000L))
            val stamp=Files.getLastModifiedTime(file.toPath())
            val old=Os.stat(file.absolutePath)
            val before=store.read()
            val bytes=file.readBytes()
            repeat(3) { service.recordPlayback(id,media,1234,false,"Movie.mp4") }
            assertEquals(before,store.update { it.copy(profiles=it.profiles.toList()) })
            val unchanged=Os.stat(file.absolutePath)
            assertEquals(old.st_dev,unchanged.st_dev)
            assertEquals(old.st_ino,unchanged.st_ino)
            assertEquals(stamp,Files.getLastModifiedTime(file.toPath()))
            assertArrayEquals(bytes,file.readBytes())
            assertEquals(before,FileHouseholdProfileStore(file).read())
            service.recordPlayback(id,media,2345,false,"Movie.mp4")
            val changed=Os.stat(file.absolutePath)
            assertEquals(old.st_dev,changed.st_dev)
            assertNotEquals(old.st_ino,changed.st_ino)
            assertFalse(bytes.contentEquals(file.readBytes()))
            val reopened=FileHouseholdProfileStore(file).read().viewing.single()
            assertEquals(2345L,reopened.positionMs)
            assertTrue(reopened.favorite)
            assertTrue(reopened.reopenAllowed)
            assertEquals("Movie.mp4",reopened.displayTitle)
            assertEquals(listOf("profiles.json"),requireNotNull(root.list()).sorted())
        }finally{root.deleteRecursively()}
    }

    @Test fun actualEmptyFirstWriteAndInvalidNoopRemainFailClosed()=runBlocking {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val root=File(context.noBackupFilesDir,"ci-noop-empty-"+UUID.randomUUID())
        val file=File(root,"profiles.json")
        val link=File(root,"link.json")
        try {
            val store=FileHouseholdProfileStore(file)
            assertFalse(file.exists())
            assertEquals(HouseholdProfiles(),store.update { it })
            assertTrue(file.isFile)
            val original=file.readBytes()
            val inode=Os.stat(file.absolutePath).st_ino
            assertEquals(HouseholdProfiles(),store.update { it })
            assertEquals(inode,Os.stat(file.absolutePath).st_ino)
            assertArrayEquals(original,file.readBytes())
            Files.createSymbolicLink(link.toPath(),file.toPath())
            var called=false
            assertTrue(runCatching { FileHouseholdProfileStore(link).update { called=true;it } }.isFailure)
            assertFalse(called)
            assertTrue(Files.isSymbolicLink(link.toPath()))
            assertArrayEquals(original,file.readBytes())
            Files.delete(link.toPath())
            val corrupt=byteArrayOf(0xc0.toByte())
            file.writeBytes(corrupt)
            assertTrue(runCatching { store.update { called=true;it } }.isFailure)
            assertFalse(called)
            assertArrayEquals(corrupt,file.readBytes())
            assertEquals(listOf("profiles.json"),requireNotNull(root.list()).sorted())
        }finally{root.deleteRecursively()}
    }
}
