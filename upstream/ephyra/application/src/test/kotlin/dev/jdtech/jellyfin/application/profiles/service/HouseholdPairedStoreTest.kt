package dev.jdtech.jellyfin.application.profiles.service

import dev.jdtech.jellyfin.domain.profiles.model.*
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import kotlin.test.*
import org.junit.jupiter.api.Test

class HouseholdPairedStoreTest {
    private val a="00000000-0000-0000-0000-000000000001"
    private val b="00000000-0000-0000-0000-000000000002"
    private val p="00000000-0000-0000-0000-000000000003"
    private val m="00000000-0000-0000-0000-000000000004"
    private val pair="00000000-0000-0000-0000-000000000005"
    private val key=HouseholdSyncKey(p,m)
    private val media=HouseholdMediaKey("local-document","a".repeat(64))
    private val binding=HouseholdLocalBinding(key,"local-profile",media)
    private val initial=HouseholdProfiles(profiles=listOf(HouseholdProfile("local-profile","Local")),activeId="local-profile",
        viewing=listOf(HouseholdViewingState("local-profile",media,positionMs=9000,displayTitle="Movie",reopenAllowed=true)))
    private val peer=HouseholdPeerState(pair,b,a,setOf(key),setOf(p))
    private val disk=ByteArray(32){(it+50).toByte()}
    private val wire=ByteArray(32){it.toByte()}
    private fun message(sequence:Long,counter:Long,favorite:Boolean=true):ByteArray {
        val rev=HouseholdRevision(counter,a)
        return HouseholdPeerEnvelope(wire,pair,a,b).use{it.seal(HouseholdPeerUpdate(pair,sequence,rev,
            viewing=HouseholdViewingPatch(key,favorite=HouseholdVersioned(rev,favorite))))}
    }
    private fun testFile(block:suspend(File)->Unit)=runBlocking {
        val root=Files.createTempDirectory("paired-store").toFile()
        try{block(File(root,"paired.enc"))}finally{root.deleteRecursively()}
    }
    @Test fun existingProfileServiceWritesAtomicOutboxAndRestarts()=testFile{file->
        HouseholdPairedStore(file,disk,pair).use{store->
            store.initialize(initial,peer,listOf(binding))
            val service=HouseholdProfileService(store)
            assertEquals(2,store.pending().size)
            service.recordPlayback("local-profile",media,12000,false)
            service.setFavorite("local-profile",media,true)
            assertEquals(4,store.pending().size)
            assertEquals(12000L,store.read().viewing.single().positionMs)
        }
        HouseholdPairedStore(file,disk,pair).use{store->
            assertEquals(true,store.read().viewing.single().favorite)
            assertEquals(listOf(1L,2L,3L,4L),store.pending().map{it.sequence})
            assertEquals(null,store.pending().last().viewing?.progress)
        }
    }
    @Test fun incomingUpdatePreservesLocalMetadataAndDoesNotEcho()=testFile{file->
        HouseholdPairedStore(file,disk,pair).use{store->
            store.initialize(initial,peer,listOf(binding))
            HouseholdPeerEnvelope(wire,pair,b,a).use{receiver->
                val result=store.receive(receiver,message(1,10))
                assertEquals(initial.viewing.single().copy(favorite=true),result.viewing.single())
                assertEquals(2,store.pending().size)
                assertFailsWith<IllegalArgumentException>{store.receive(receiver,message(1,10))}
            }
        }
        HouseholdPairedStore(file,disk,pair).use{store->
            HouseholdPeerEnvelope(wire,pair,b,a).use{receiver->
                assertFailsWith<IllegalArgumentException>{store.receive(receiver,message(1,10))}
                assertFalse(store.receive(receiver,message(2,11,false)).viewing.single().favorite)
            }
        }
    }
    @Test fun deletingMappedProfileRevokesAndCannotResurrect()=testFile{file->
        HouseholdPairedStore(file,disk,pair).use{store->
            store.initialize(initial,peer,listOf(binding))
            HouseholdProfileService(store).delete("local-profile")
            assertTrue(store.read().profiles.isEmpty())
            assertTrue(store.pending().isEmpty())
            HouseholdPeerEnvelope(wire,pair,b,a).use{receiver->
                assertFailsWith<IllegalArgumentException>{store.receive(receiver,message(1,10))}
            }
        }
    }
    @Test fun addingPinRevokesWithoutExposingCredential()=testFile{file->
        HouseholdPairedStore(file,disk,pair).use{store->
            store.initialize(initial,peer,listOf(binding))
            HouseholdProfileService(store).changePin("local-profile",null,"1234")
            assertNotNull(store.read().profiles.single().pin)
            assertTrue(store.pending().isEmpty())
            assertFalse(file.readBytes().decodeToString().contains("local-profile"))
        }
    }
    @Test fun failedReceiveAndFailedTransformPreserveExactBytes()=testFile{file->
        HouseholdPairedStore(file,disk,pair).use{store->
            store.initialize(initial,peer,listOf(binding))
            val before=file.readBytes()
            assertFailsWith<IllegalStateException>{store.update{error("refuse")}}
            HouseholdPeerEnvelope(wire,pair,b,a).use{receiver->
                assertFailsWith<IllegalArgumentException>{store.receive(receiver,message(2,10))}
            }
            assertContentEquals(before,file.readBytes())
        }
    }
    @Test fun backupDoesNotIncludePairingOrOutbox()=testFile{file->
        HouseholdPairedStore(file,disk,pair).use{store->
            store.initialize(initial,peer,listOf(binding))
            val backup=HouseholdProfileService(store).exportBackup()
            assertFalse(backup.decodeToString().contains(pair))
            assertFalse(HouseholdBackup.decode(backup).viewing.single().reopenAllowed)
        }
    }

    @Test fun foreignFileTypesCannotBeReadOrReplaced()=testFile{file->
        val original=File(file.parentFile,"original.enc")
        HouseholdPairedStore(original,disk,pair).use{it.initialize(initial,peer,listOf(binding))}
        val before=original.readBytes()
        Files.createSymbolicLink(file.toPath(),original.toPath())
        HouseholdPairedStore(file,disk,pair).use{store->
            assertFails{store.read()}
            assertFails{store.update{it}}
            assertFails{store.initialize(initial,peer,listOf(binding))}
        }
        assertTrue(Files.isSymbolicLink(file.toPath()))
        assertContentEquals(before,original.readBytes())
        Files.delete(file.toPath())
        Files.createSymbolicLink(file.toPath(),File(file.parentFile,"missing.enc").toPath())
        HouseholdPairedStore(file,disk,pair).use{store->
            assertFails{store.initialize(initial,peer,listOf(binding))}
        }
        assertTrue(Files.isSymbolicLink(file.toPath()))
        Files.delete(file.toPath())
        assertTrue(file.mkdir())
        HouseholdPairedStore(file,disk,pair).use{store->
            assertFails{store.read()}
            assertFails{store.initialize(initial,peer,listOf(binding))}
        }
        assertTrue(file.isDirectory)
    }
    @Test fun missingArchiveCannotBeRecreatedByOrdinaryWrite()=testFile{file->
        HouseholdPairedFile(file,disk,pair).use{storage->
            storage.initialize(byteArrayOf(42))
            assertContentEquals(byteArrayOf(42),storage.read())
            assertTrue(file.delete())
            assertFails{storage.write(byteArrayOf(43))}
            assertFalse(file.exists())
        }
    }
    @Test fun authenticatedArchiveRejectsWrongKeyAndTamperingWithoutReset()=testFile{file->
        HouseholdPairedStore(file,disk,pair).use{it.initialize(initial,peer,listOf(binding))}
        val before=file.readBytes()
        HouseholdPairedStore(file,ByteArray(32){99},pair).use{store->
            assertFails{store.read()}
            assertFails{store.update{it}}
        }
        assertContentEquals(before,file.readBytes())
        val tampered=before.copyOf()
        tampered[tampered.lastIndex]=(tampered.last().toInt() xor 1).toByte()
        file.writeBytes(tampered)
        HouseholdPairedStore(file,disk,pair).use{store->
            assertFails{store.read()}
            assertFails{store.update{it}}
        }
        assertContentEquals(tampered,file.readBytes())
    }

    @Test fun launchPreferenceSurvivesEncryptedPeerDeliveryAndRetryWithoutChangingOtherProfiles()=testFile{file->
        val otherFile = File(file.parentFile, "other.enc")
        val otherDisk = ByteArray(32){(it+100).toByte()}
        val otherMedia = HouseholdMediaKey("local-document", "b".repeat(64))
        val otherBinding = HouseholdLocalBinding(key, "remote-profile", otherMedia)
        val unbound = HouseholdProfile("unbound", "Independent",
            presentation = HouseholdPresentation(launchScreen = HouseholdLaunchScreen.CONTINUE_WATCHING))
        val leftInitial = initial.copy(profiles = initial.profiles + unbound)
        val rightInitial = HouseholdProfiles(
            profiles = listOf(HouseholdProfile("remote-profile", "Remote"), unbound),
            activeId = "remote-profile",
            viewing = listOf(HouseholdViewingState("remote-profile", otherMedia, positionMs = 9000,
                displayTitle = "Remote title", reopenAllowed = false)))
        val rightPeer = HouseholdPeerState(pair, a, b, setOf(key), setOf(p))
        lateinit var persistedPacket: ByteArray
        HouseholdPeerEnvelope(wire,pair,b,a).use{leftEnvelope->
            HouseholdPeerEnvelope(wire,pair,a,b).use{rightEnvelope->
                HouseholdPairedStore(file,disk,pair).use{left->
                    HouseholdPairedStore(otherFile,otherDisk,pair).use{right->
                        left.initialize(leftInitial,peer,listOf(binding))
                        right.initialize(rightInitial,rightPeer,listOf(otherBinding))
                        suspend fun drain(sender: HouseholdPairedStore, receiver: HouseholdPairedStore,
                                          outgoing: HouseholdPeerEnvelope, incoming: HouseholdPeerEnvelope) {
                            repeat(2) {
                                val packet = assertNotNull(sender.prepareNext(outgoing))
                                sender.acknowledgeDelivery(outgoing, receiver.receiveAndAcknowledge(incoming, packet))
                            }
                            assertNull(sender.prepareNext(outgoing))
                        }
                        drain(left,right,leftEnvelope,rightEnvelope)
                        drain(right,left,rightEnvelope,leftEnvelope)
                        assertEquals(leftInitial,left.read())
                        assertEquals(rightInitial,right.read())
                        val service=HouseholdProfileService(left)
                        val changed=service.setLaunchScreen("local-profile",HouseholdLaunchScreen.FAVORITES)
                        assertEquals(leftInitial.copy(profiles=listOf(
                            leftInitial.profiles.first().copy(presentation=HouseholdPresentation(launchScreen=HouseholdLaunchScreen.FAVORITES)),unbound)),changed)
                        assertEquals(1,left.pending().size)
                        assertNull(left.pending().single().viewing)
                        persistedPacket=assertNotNull(left.prepareNext(leftEnvelope))
                        assertContentEquals(persistedPacket,left.prepareNext(leftEnvelope))
                    }
                }
                // All original store owners are closed before reopening.
                HouseholdPairedStore(file,disk,pair).use{reopened->
                    HouseholdPairedStore(otherFile,otherDisk,pair).use{right->
                        val packet=assertNotNull(reopened.prepareNext(leftEnvelope))
                        assertContentEquals(persistedPacket,packet)
                        val changed=reopened.read()
                        assertEquals(HouseholdLaunchScreen.FAVORITES,changed.profiles.first().presentation.launchScreen)
                        val ack=right.receiveAndAcknowledge(rightEnvelope,packet)
                        val updated=right.read()
                        assertEquals(rightInitial.copy(profiles=listOf(
                            rightInitial.profiles.first().copy(presentation=HouseholdPresentation(launchScreen=HouseholdLaunchScreen.FAVORITES)),unbound)),updated)
                        val bytes=otherFile.readBytes()
                        assertContentEquals(ack,right.receiveAndAcknowledge(rightEnvelope,packet))
                        assertContentEquals(bytes,otherFile.readBytes())
                        assertTrue(right.pending().isEmpty())
                        reopened.acknowledgeDelivery(leftEnvelope,ack)
                        assertTrue(reopened.pending().isEmpty())
                        assertEquals(changed,reopened.read())
                    }
                }
                HouseholdPairedStore(otherFile,otherDisk,pair).use{right->
                    assertEquals(HouseholdLaunchScreen.FAVORITES,right.read().profiles.first().presentation.launchScreen)
                    assertEquals(rightInitial.viewing,right.read().viewing)
                    assertEquals(unbound,right.read().profiles.last())
                    assertTrue(right.pending().isEmpty())
                }
            }
        }
    }
}
