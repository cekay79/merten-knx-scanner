package de.cekay.mertenknx.learning

import android.util.AtomicFile
import de.cekay.mertenknx.control.ControlKind
import de.cekay.mertenknx.control.ControlPolicy
import de.cekay.mertenknx.control.HomeRoom
import de.cekay.mertenknx.control.Permission
import de.cekay.mertenknx.control.RoomBinding
import de.cekay.mertenknx.control.RoomSlot
import de.cekay.mertenknx.control.matches
import de.cekay.mertenknx.control.supports
import de.cekay.mertenknx.control.withoutOrphanFeedback
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException

internal data class Inventory(
    val groups: List<GroupStats> = emptyList(),
    val assignments: List<Assignment> = emptyList(),
    val permissions: Map<String, Permission> = emptyMap(),
    val bindings: List<RoomBinding> = emptyList()
) {
    // Only the private per-gateway file may retain approvals. The same projection is
    // applied to the entire merge result, including unchanged local addresses.
    fun withoutApprovals(): Inventory = copy(
        permissions = emptyMap(),
        groups = groups.map { if (it.confirmedShift == null) it else it.copy(confirmedShift = null) }
    )

    fun encode(): String {
        val records = JSONArray()
        for (item in assignments) records.put(JSONObject()
            .put("address", item.address).put("room", item.room)
            .put("name", item.name).put("type", item.type.name)
            .apply {
                item.profile?.let { profile ->
                    put("thermostat", JSONObject().put("source", profile.source)
                        .put("target", profile.target).put("base", profile.base))
                }
                permissions[item.address]?.let { grant ->
                    put("controlKind", grant.kind.name)
                    put("controlGateway", grant.gatewayKey)
                }
            })
        val layout = JSONArray(bindings.map {
            JSONObject().put("room", it.room.name).put("slot", it.slot.name).put("address", it.address)
        })
        return JSONObject().put("groups", JSONArray(groups.map { it.toJson() }))
            .put("assignments", records).put("bindings", layout).toString()
    }

    companion object {
        fun decode(raw: String): Inventory = decode(raw, local = true)

        // Called only after validating the backup envelope and bounding input sizes.
        fun decodeBackupPayload(raw: String): Inventory = decode(raw, local = false).withoutApprovals()

        private fun decode(raw: String, local: Boolean): Inventory {
            val root = JSONObject(raw)
            val observations = root.getJSONArray("groups")
            val items = root.getJSONArray("assignments")
            val groups = (0 until minOf(observations.length(), LearningEngine.MAX_GROUPS))
                .mapNotNull { observations.optJSONObject(it)?.let { row -> GroupStats.fromJson(row) } }
            // 1.2 files and unknown command types never grant write permission.
            val permissions = mutableMapOf<String, Permission>()
            val assigned = List(items.length()) { i ->
                val item = items.getJSONObject(i)
                val key = item.optString("controlGateway")
                val kind = ControlKind.entries.firstOrNull { it.name == item.optString("controlKind") }
                if (local && kind != null && key.isNotBlank()) {
                    permissions[item.getString("address")] = Permission(key, kind)
                }
                val type = FunctionType.valueOf(item.getString("type"))
                val address = item.getString("address")
                val profile = item.optJSONObject("thermostat")?.takeIf { type == FunctionType.OFFSET }?.let {
                    ThermostatProfile(it.optString("source"), it.optString("target"), it.optInt("base"))
                        .takeIf { value -> value.validFor(address) }
                }
                Assignment(address, item.getString("room"), item.getString("name"), type, profile)
            }
            // A damaged record must never reactivate a grant when the address reappears.
            // Discard ambiguous rows as well, so each UI key still identifies one mapping.
            val byAddress = groups.groupBy { it.address }.mapNotNull { it.value.singleOrNull() }
                .associateBy { it.address }
            val unique = assigned.groupBy { it.address }.mapNotNull { it.value.singleOrNull() }
            val bindings = decodeBindings(root, unique, permissions)
            if (permissions.isEmpty()) return Inventory(byAddress.values.toList(), unique, bindings = bindings)
            val snapshot = LearningState(groups = byAddress.values.toList(), assignments = unique, bindings = bindings)
            val valid = unique.mapNotNull { item ->
                if (item.type == FunctionType.OFFSET && snapshot.checkedBase(item) == null) return@mapNotNull null
                if (unique.any { it.profile?.target == item.address }) return@mapNotNull null
                val grant = permissions[item.address] ?: return@mapNotNull null
                if (ControlPolicy.compatible(item, byAddress[item.address]) != grant.kind) return@mapNotNull null
                item.address to grant
            }.toMap()
            return Inventory(snapshot.groups, unique, valid, bindings)
        }

        private fun decodeBindings(
            root: JSONObject, assignments: List<Assignment>, permissions: MutableMap<String, Permission>
        ): List<RoomBinding> {
            val rows = root.optJSONArray("bindings") ?: return emptyList()
            // Even a conflicting or orphaned status binding must not restore a persisted grant.
            for (index in 0 until rows.length()) {
                val row = rows.optJSONObject(index) ?: continue
                if (row.optString("slot") == RoomSlot.FEEDBACK.name) permissions.remove(row.optString("address"))
            }
            val maxSlots = HomeRoom.entries.sumOf { room -> RoomSlot.entries.count { room.supports(it) } }
            if (rows.length() > maxSlots) return emptyList()
            val layout = (0 until rows.length()).mapNotNull { index ->
                val row = rows.optJSONObject(index) ?: return@mapNotNull null
                val room = HomeRoom.entries.firstOrNull { it.name == row.optString("room") }
                    ?: return@mapNotNull null
                val slot = RoomSlot.entries.firstOrNull { it.name == row.optString("slot") }
                    ?: return@mapNotNull null
                RoomBinding(room, slot, row.optString("address"))
            }
            // Neither side of a conflict can safely identify a control.
            val bySlot = layout.groupingBy { it.room to it.slot }.eachCount()
            val byAddress = layout.groupingBy { it.address }.eachCount()
            val known = assignments.associateBy { it.address }
            return layout.filter { binding ->
                bySlot[binding.room to binding.slot] == 1 && byAddress[binding.address] == 1 &&
                    known[binding.address]?.let { binding.matches(it) } == true
            }.withoutOrphanFeedback()
        }
    }
}

// One file per gateway in noBackupFilesDir. Never persist raw telegram history.
internal class InventoryFile(root: File, id: String) {
    private val file = AtomicFile(File(root, "knx-${android.util.Base64.encodeToString(
        id.toByteArray(), android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP
    )}.json"))

    fun read(): Inventory = try {
        Inventory.decode(file.openRead().bufferedReader().use { it.readText() })
    } catch (_: FileNotFoundException) {
        Inventory()
    }

    fun write(data: Inventory) {
        val content = data.encode().toByteArray()
        val out = file.startWrite()
        try {
            out.write(content)
            file.finishWrite(out)
        } catch (e: Exception) {
            file.failWrite(out)
            throw e
        }
        // AtomicFile can log a failed rename without throwing. Check the committed data.
        check(content.contentEquals(file.readFully()))
    }
}
