package de.cekay.mertenknx.learning

import android.util.AtomicFile
import de.cekay.mertenknx.control.ControlKind
import de.cekay.mertenknx.control.Permission
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException

internal data class Inventory(
    val groups: List<GroupStats> = emptyList(),
    val assignments: List<Assignment> = emptyList(),
    val permissions: Map<String, Permission> = emptyMap()
) {
    fun encode(): String {
        val records = JSONArray()
        for (item in assignments) records.put(JSONObject()
            .put("address", item.address).put("room", item.room)
            .put("name", item.name).put("type", item.type.name)
            .apply {
                permissions[item.address]?.let { grant ->
                    put("controlKind", grant.kind.name)
                    put("controlGateway", grant.gatewayKey)
                }
            })
        return JSONObject().put("groups", JSONArray(groups.map { it.toJson() }))
            .put("assignments", records).toString()
    }

    companion object {
        fun decode(raw: String): Inventory {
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
                if (kind != null && key.isNotBlank()) {
                    permissions[item.getString("address")] = Permission(key, kind)
                }
                Assignment(item.getString("address"), item.getString("room"), item.getString("name"),
                    FunctionType.valueOf(item.getString("type")))
            }
            return Inventory(groups, assigned, permissions)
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
    }
}
