package de.cekay.mertenknx.learning

import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException

internal data class Inventory(
    val groups: List<GroupStats> = emptyList(),
    val assignments: List<Assignment> = emptyList()
) {
    fun encode(): String {
        val records = JSONArray()
        for (item in assignments) records.put(JSONObject()
            .put("address", item.address).put("room", item.room)
            .put("name", item.name).put("type", item.type.name))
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
            val assigned = List(items.length()) { i ->
                val item = items.getJSONObject(i)
                Assignment(item.getString("address"), item.getString("room"), item.getString("name"),
                    FunctionType.valueOf(item.getString("type")))
            }
            return Inventory(groups, assigned)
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
