package de.cekay.mertenknx.learning

import de.cekay.mertenknx.control.*
import de.cekay.mertenknx.knx.DiscoveredKnxDevice
import de.cekay.mertenknx.knx.MertenMatchTier
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.time.Instant

class InventoryBackupTest {
    private val gateway = DiscoveredKnxDevice(
        id = "fixture", ipAddress = "192.168.10.2", friendlyName = "Test",
        individualAddress = "1.1.0", topologyRole = "", knxMedium = "",
        serialNumberHex = "112233445566", knxManufacturerCode = null, macAddress = "", multicastAddress = "",
        projectInstallationId = 0, programmingModeActive = false, vendorName = "", detectedModelHint = "",
        matchTier = MertenMatchTier.STANDARD_KNX_GATEWAY
    )
    private val group = GroupStats("1/2/3", 3, 2, 1, "1.1.1", "12:00", listOf(1), true, 123)
    private val assignment = Assignment(group.address, "Küche", "Decke & Tür", FunctionType.LIGHT)
    private val binding = RoomBinding(HomeRoom.KITCHEN, RoomSlot.LIGHT, group.address)
    private val grant = Permission(gateway.controlKey(), ControlKind.SWITCH)
    private val empty = LearningState(gateway = gateway)
    private val full = empty.copy(groups = listOf(group), assignments = listOf(assignment),
        bindings = listOf(binding), permissions = mapOf(group.address to grant))
    private val now = Instant.parse("2026-01-02T03:04:05Z")
    private fun encode(state: LearningState = full) = InventoryBackup.encode(state, now)
    private fun read(text: String = encode()) = InventoryBackup.read(text.byteInputStream(), gateway)
    private fun modified(change: JSONObject.() -> Unit): String {
        val root = JSONObject(encode())
        root.getJSONObject("inventory").change()
        return root.toString()
    }

    @Test fun roundTripExcludesPermissionsGatewayKeysAndCommandEvidence() {
        val text = encode(full.copy(groups = listOf(group.copy(confirmedShift = 5))))
        for (field in listOf("controlKind", "controlGateway", "confirmedShift", gateway.serialNumberHex,
            gateway.ipAddress, gateway.controlKey())) assertFalse(text.contains(field))
        val backup = read(text)
        assertEquals(now, backup.createdAt)
        assertEquals(Inventory(full.groups, full.assignments, bindings = full.bindings), backup.inventory)
        assertEquals(emptyList<GroupStats>(), read(encode(full.copy(groups = emptyList()))).inventory.groups)
    }

    @Test fun injectedCompatibleGrantCannotSurviveEitherModeOrRestart() {
        val backup = read(modified {
            getJSONArray("assignments").getJSONObject(0)
                .put("controlGateway", grant.gatewayKey).put("controlKind", grant.kind.name)
        })
        assertNotNull(ControlPolicy.command(full, ControlPolicy.items(full).single(), 1))
        val plan = RestorePreview(full, backup)
        for (replace in listOf(false, true)) {
            val after = plan.confirmed(full, replace)
            assertTrue(after.permissions.isEmpty())
            val session = LearningSession().apply { select(gateway); loaded(Inventory.decode(after.encode())) }
            val item = ControlPolicy.items(session.state.value).single()
            assertNull(item.approved)
            assertNull(ControlPolicy.command(session.state.value, item, 1))
            assertTrue(session.approve(item, ControlKind.SWITCH))
        }
    }

    @Test fun onlyPrivateStorageMayRestoreAnApproval() {
        val privateFile = Inventory(full.groups, full.assignments, full.permissions, full.bindings).encode()
        assertTrue(privateFile.contains("controlKind"))
        assertTrue(privateFile.contains("controlGateway"))
        assertEquals(full.permissions, Inventory.decode(privateFile).permissions)
        assertTrue(Inventory.decodeBackupPayload(privateFile).permissions.isEmpty())
        assertThrows(BackupError::class.java) { read(privateFile) }
        val forged = JSONObject(encode()).put("inventory", JSONObject(privateFile))
        val backup = read(forged.toString())
        assertEquals(1, backup.ignoredGrantRows)
        assertTrue(backup.inventory.permissions.isEmpty())
        assertEquals(0, read().ignoredGrantRows)
    }

    @Test fun partialGrantsAndOldCommandEvidenceAreIgnoredAndDuplicatesRejected() {
        for (field in listOf("controlKind", "controlGateway")) {
            val text = modified {
                getJSONArray("assignments").getJSONObject(0)
                    .put(field, if (field == "controlKind") grant.kind.name else grant.gatewayKey)
                getJSONArray("groups").getJSONObject(0).put("confirmedShift", 5)
            }
            val backup = read(text)
            assertEquals(1, backup.ignoredGrantRows)
            assertTrue(backup.inventory.permissions.isEmpty())
            assertNull(backup.inventory.groups.single().confirmedShift)
            val duplicate = text.replace("\"$field\":", "\"$field\":\"x\",\"$field\":")
            assertThrows(BackupError::class.java) { read(duplicate) }
        }
    }

    @Test fun addingAnAddressRevokesUnrelatedLocalGrantsOnlyAfterConfirmation() = runBlocking {
        val other = "2/2/2"
        val local = Inventory(listOf(group.copy(address = other, confirmedShift = 5)),
            listOf(assignment.copy(address = other)), mapOf(other to grant))
        val session = LearningSession().apply { select(gateway); loaded(local) }
        val before = session.state.value
        val plan = RestorePreview(before, read(modified {
            getJSONArray("assignments").getJSONObject(0)
                .put("controlKind", "SWITCH").put("controlGateway", grant.gatewayKey)
        }))
        assertSame(before, session.state.value)
        assertEquals(local.permissions, before.permissions)
        assertTrue(plan.additions.isNotEmpty())
        var committed = ""
        session.restoreInventory(plan, false) { next ->
            assertFalse(session.approve(ControlPolicy.items(before).single(), ControlKind.SWITCH))
            committed = next.encode()
        }
        assertFalse(committed.contains("controlKind"))
        assertFalse(committed.contains("controlGateway"))
        assertFalse(committed.contains("confirmedShift"))
        val restarted = LearningSession().apply { select(gateway); loaded(Inventory.decode(committed)) }
        for (state in listOf(session.state.value, restarted.state.value)) {
            assertEquals(setOf(other, group.address), state.assignments.map { it.address }.toSet())
            assertTrue(state.permissions.isEmpty())
            ControlPolicy.items(state).forEach {
                assertNull(it.approved)
                assertNull(ControlPolicy.command(state, it, 1))
            }
        }
    }

    @Test fun aChangedSnapshotCannotReachTheWriterEvenForReplacement() = runBlocking {
        val session = LearningSession().apply { select(gateway); loaded(read().inventory) }
        val plan = RestorePreview(session.state.value, read())
        assertTrue(session.approve(ControlPolicy.items(session.state.value).single(), ControlKind.SWITCH))
        try {
            session.restoreInventory(plan, true) { fail("stale preview reached persistence") }
            fail("stale preview was accepted")
        } catch (_: BackupError) {
            assertEquals(full.permissions, session.state.value.permissions)
            assertFalse(session.restoring)
        }
    }

    @Test fun sharedClimateZoneReportsNewlyHiddenKitchenController() {
        fun controller(room: HomeRoom, address: String) = empty.copy(
            assignments = listOf(Assignment(address, room.label, "Soll", FunctionType.SETPOINT)),
            bindings = listOf(RoomBinding(room, RoomSlot.TARGET, address))
        )
        val kitchen = controller(HomeRoom.KITCHEN, "1/1/1")
        val living = controller(HomeRoom.LIVING, "1/1/2")
        val plan = RestorePreview(kitchen, read(encode(living)))
        assertNull(plan.merged)
        assertTrue(plan.conflicts.single().contains("1/1/1"))
        assertNull(plan.replacementWarning)
        val both = kitchen.copy(assignments = kitchen.assignments + living.assignments,
            bindings = kitchen.bindings + living.bindings)
        val replace = RestorePreview(empty, read(encode(both)))
        assertTrue(requireNotNull(replace.replacementWarning).contains("Wohnzimmer"))
        assertEquals(both.bindings, replace.confirmed(empty, true).bindings)
    }

    @Test fun feedbackNeedsItsLightAndRemainsReadOnly() {
        val address = "1/2/4"
        val pair = full.copy(groups = full.groups + group.copy(address = address),
            assignments = full.assignments + assignment.copy(address = address, name = "Status"),
            bindings = full.bindings + binding.copy(address = address, slot = RoomSlot.FEEDBACK))
        val text = JSONObject(encode(pair))
        val payload = text.getJSONObject("inventory")
        payload.getJSONArray("assignments").getJSONObject(1)
            .put("controlGateway", grant.gatewayKey).put("controlKind", "SWITCH")
        val restored = RestorePreview(empty, read(text.toString())).confirmed(empty, false)
        val session = LearningSession().apply { select(gateway); loaded(Inventory.decode(restored.encode())) }
        val feedback = ControlPolicy.items(session.state.value).single { it.assignment.address == address }
        assertTrue(feedback.options.isEmpty())
        assertFalse(session.approve(feedback, ControlKind.SWITCH))
        payload.getJSONArray("bindings").remove(0)
        assertThrows(BackupError::class.java) { read(text.toString()) }
    }

    @Test fun rejectsWrongEnvelopeDeviceAndMalformedJson() {
        val text = encode()
        val invalid = listOf(text.dropLast(1), "$text {}", "[]", "{}", "/* x */$text",
            text.replaceFirst("{", "{\"version\":1,"), text.replace("\"version\":1", "\"version\":\"1\""),
            JSONObject(text).put("version", 2).toString(), JSONObject(text).put("format", "other").toString(),
            JSONObject(text).put("createdAt", "yesterday").toString(), "[".repeat(50000))
        invalid.forEach { assertThrows(BackupError::class.java) { read(it) } }
        assertThrows(BackupError::class.java) {
            InventoryBackup.read(text.byteInputStream(), gateway.copy(serialNumberHex = "other"))
        }
        assertThrows(BackupError::class.java) { read(" ".repeat(InventoryBackup.MAX_BYTES + 1)) }
        assertThrows(Exception::class.java) {
            InventoryBackup.read((text.toByteArray() + 0xff.toByte()).inputStream(), gateway)
        }
    }

    @Test fun neverSilentlyDropsOrCoercesDamagedRows() {
        val invalid = listOf(
            modified { getJSONArray("groups").apply { put(get(0)) } },
            modified { getJSONArray("assignments").apply { put(get(0)) } },
            modified { getJSONArray("bindings").apply { put(get(0)) } },
            modified { getJSONArray("bindings").getJSONObject(0).put("slot", "HEAT") },
            modified { getJSONArray("bindings").getJSONObject(0).put("address", "1/2/4") },
            modified { getJSONArray("assignments").getJSONObject(0).put("type", "UNKNOWN") },
            modified { getJSONArray("assignments").getJSONObject(0).put("name", "a".repeat(81)) },
            modified { getJSONArray("assignments").getJSONObject(0).put("room", " ") },
            modified { getJSONArray("groups").getJSONObject(0).put("count", "3") },
            modified { getJSONArray("groups").getJSONObject(0).put("address", "0/0/0") },
            modified { getJSONArray("groups").getJSONObject(0).getJSONArray("payload").put(0, 256) },
            modified { getJSONArray("groups").apply { repeat(LearningEngine.MAX_GROUPS) { put(get(0)) } } },
            modified { remove("bindings"); getJSONArray("assignments").getJSONObject(0).put("address", "32/1/1") }
        )
        invalid.forEachIndexed { index, text ->
            assertThrows("case $index", BackupError::class.java) { read(text) }
        }
    }

    @Test fun mergeKeepsLocalObservationsAndUnrelatedMappingsWithoutDoublingCounters() {
        val local = full.copy(groups = listOf(group.copy(count = 4)),
            assignments = listOf(assignment.copy(address = "2/2/2")), bindings = emptyList())
        val plan = RestorePreview(local, read())
        assertEquals(1, plan.changedGroups)
        assertTrue(plan.conflicts.isEmpty())
        assertTrue(plan.removals.single().contains("2/2/2"))
        val result = plan.confirmed(local, false)
        assertEquals(4, result.groups.single().count)
        assertEquals(local.assignments + assignment, result.assignments)
        assertEquals(listOf(binding), result.bindings)
        assertEquals(3, plan.confirmed(local, true).groups.single().count)
        assertEquals(listOf(assignment), plan.confirmed(local, true).assignments)
    }

    @Test fun conflictsIncludeAddressSlotAndReverseBindingAndBlockMerge() {
        val other = "2/1/1"
        for (local in listOf(
            full.copy(assignments = listOf(assignment.copy(name = "Alt"))),
            full.copy(bindings = listOf(binding.copy(room = HomeRoom.BATH))),
            full.copy(assignments = listOf(assignment.copy(address = other)),
                bindings = listOf(binding.copy(address = other)))
        )) {
            val plan = RestorePreview(local, read())
            assertTrue(plan.conflicts.isNotEmpty())
            assertNull(plan.merged)
            assertThrows(BackupError::class.java) { plan.confirmed(local, false) }
            assertEquals(plan.incoming, plan.confirmed(local, true))
        }
    }

    @Test fun refusesOverflowAndStaleOrActivePreviews() {
        val local = empty.copy(groups = List(512) { group.copy(address = "4/${it / 256}/${it % 256}") })
        val plan = RestorePreview(local, read())
        assertNull(plan.merged)
        assertThrows(BackupError::class.java) { plan.confirmed(full, true) }
        assertThrows(Exception::class.java) { RestorePreview(empty.copy(active = true), read()) }
        assertThrows(Exception::class.java) { RestorePreview(empty.copy(loading = true), read()) }
        assertThrows(Exception::class.java) { RestorePreview(empty.copy(gateway = gateway.copy(id = "other")), read()) }
    }

    @Test fun failedWriteLeavesOriginalStateAndSuccessfulCommitBlocksConcurrentEdits() = runBlocking {
        val session = LearningSession().apply {
            select(gateway)
            loaded(Inventory(full.groups, full.assignments, full.permissions, full.bindings))
        }
        val original = session.state.value
        val plan = RestorePreview(original, read(encode(full.copy(assignments = listOf(assignment.copy(name = "Neu"))))))
        try {
            session.restoreInventory(plan, true) { throw IOException() }
            fail("expected write failure")
        } catch (_: IOException) {
            assertEquals(original, session.state.value)
            assertFalse(session.restoring)
        }
        val retry = RestorePreview(session.state.value, plan.backup)
        session.restoreInventory(retry, true) {
            assertTrue(session.state.value.loading)
            assertTrue(it.permissions.isEmpty())
            session.select(gateway.copy(id = "other"))
            session.remove(group.address)
            assertEquals(original.assignments, session.state.value.assignments)
            assertEquals(gateway, session.state.value.gateway)
        }
        assertFalse(session.state.value.loading)
        assertTrue(session.state.value.permissions.isEmpty())
        assertEquals("Neu", session.state.value.assignments.single().name)
    }
}
