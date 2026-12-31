package de.cekay.mertenknx.learning

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import de.cekay.mertenknx.control.HomeRoom
import de.cekay.mertenknx.control.RoomSlot
import de.cekay.mertenknx.control.controlKey
import de.cekay.mertenknx.knx.DiscoveredKnxDevice
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.time.Instant
import java.util.Base64

internal class BackupError(message: String) : Exception(message)

internal class InventoryBackup private constructor(
    val createdAt: Instant, val inventory: Inventory, private val gateway: String,
    val ignoredGrantRows: Int
) {
    fun matches(device: DiscoveredKnxDevice) = gateway == fingerprint(device)

    companion object {
        const val VERSION = 1
        const val MAX_BYTES = 2 * 1024 * 1024
        const val MAX_ASSIGNMENTS = 4096
        private const val FORMAT = "de.cekay.mertenknx.inventory"

        // A mix-up check, not proof of authenticity. No raw gateway key in a portable file.
        private fun fingerprint(device: DiscoveredKnxDevice): String = Base64.getUrlEncoder()
            .withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256")
                .digest(device.controlKey().toByteArray()))

        fun encode(state: LearningState, now: Instant = Instant.now()): String {
            require(!state.loading && !state.active)
            val data = Inventory(state.groups, state.assignments, bindings = state.bindings).withoutApprovals()
            val text = JsonObject().apply {
                addProperty("format", FORMAT)
                addProperty("version", VERSION)
                addProperty("createdAt", now.toString())
                addProperty("gateway", fingerprint(requireNotNull(state.gateway)))
                add("inventory", JsonParser.parseString(data.encode()))
            }.toString()
            // Never report a successful export of data this version cannot restore.
            read(text.byteInputStream(), requireNotNull(state.gateway))
            return text
        }

        fun read(input: InputStream, device: DiscoveredKnxDevice): InventoryBackup {
            val bytes = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                if (bytes.size() + n > MAX_BYTES) throw BackupError("Sicherung größer als 2 MiB.")
                require(n > 0)
                bytes.write(buffer, 0, n)
            }
            return try {
                parse(Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes.toByteArray())).toString(), device)
            } catch (e: BackupError) {
                throw e
            } catch (_: Exception) {
                // Do not surface arbitrary document contents or parser exception text in the UI.
                throw BackupError("Ungültige Sicherung. JSON-Format, Adressen und Raumzuordnungen prüfen.")
            }
        }

        private fun parse(text: String, device: DiscoveredKnxDevice): InventoryBackup {
            val root = JsonReader(text.reader()).use { reader ->
                reader.strictness = Strictness.STRICT
                val value = reader.value(0).asJsonObject
                require(reader.peek() == JsonToken.END_DOCUMENT)
                value
            }
            if (root["format"] != JsonPrimitive(FORMAT)) throw BackupError("Keine KNX-Lerndatensicherung.")
            if (root["version"] != JsonPrimitive(VERSION)) throw BackupError("Unbekannte Sicherungsversion.")
            if (root["gateway"] != JsonPrimitive(fingerprint(device))) {
                throw BackupError("Sicherung gehört zu einer anderen KNX-Schnittstelle.")
            }
            require(root.size() == 5)
            val created = Instant.parse(root["createdAt"].asString)
            require(created.epochSecond in 0..253402300799L)
            val raw = root.getAsJsonObject("inventory")
            // Display even partial grant records. Remove both keys before decoding.
            val ignored = raw.getAsJsonArray("assignments").count {
                val kind = it.asJsonObject.remove("controlKind")
                val key = it.asJsonObject.remove("controlGateway")
                kind != null || key != null
            }
            raw.getAsJsonArray("groups").forEach { it.asJsonObject.remove("confirmedShift") }
            val data = Inventory.decodeBackupPayload(raw.toString())
            // The on-device reader tolerates damaged legacy rows. Backups must be lossless.
            if (JsonParser.parseString(data.encode()) != raw) {
                throw BackupError("Ungültige, doppelte oder widersprüchliche Einträge in der Sicherung.")
            }
            if (data.groups.isEmpty() && data.assignments.isEmpty()) throw BackupError("Die Sicherung ist leer.")
            data.validateMappings()
            return InventoryBackup(created, data, fingerprint(device), ignored)
        }

        // Bound nesting and collection sizes before allocating the inventory. Reject duplicate
        // keys, nulls and non-integers instead of relying on platform-specific JSON coercion.
        private fun JsonReader.value(depth: Int, field: String = ""): JsonElement {
            require(depth <= 5)
            return when (peek()) {
                JsonToken.BEGIN_OBJECT -> {
                    require(depth == 0 || depth == 1 && field == "inventory" ||
                        depth == 3 && field == "" || depth == 4 && field == "thermostat")
                    beginObject()
                    val obj = JsonObject()
                    while (hasNext()) {
                        val key = nextName()
                        require(key.length <= 32 && !obj.has(key) && obj.size() < 16)
                        obj.add(key, value(depth + 1, key))
                    }
                    endObject()
                    obj
                }
                JsonToken.BEGIN_ARRAY -> {
                    if (depth == 1) throw BackupError("Bitte eine versionierte KNX-Sicherung auswählen.")
                    require(depth == 2 && field != "payload" || depth == 4 && field == "payload")
                    val limit = when (field) {
                        "groups" -> LearningEngine.MAX_GROUPS
                        "assignments" -> MAX_ASSIGNMENTS
                        "bindings" -> HomeRoom.entries.size * RoomSlot.entries.size
                        "payload" -> 254
                        else -> throw BackupError("Unbekannte Liste in der Sicherung.")
                    }
                    beginArray()
                    val array = JsonArray()
                    while (hasNext()) {
                        require(array.size() < limit)
                        if (field == "payload") require(peek() == JsonToken.NUMBER)
                        else require(peek() == JsonToken.BEGIN_OBJECT)
                        array.add(value(depth + 1))
                    }
                    endArray()
                    array
                }
                JsonToken.NUMBER -> JsonPrimitive(nextString().toLong())
                JsonToken.BOOLEAN -> JsonPrimitive(nextBoolean())
                JsonToken.STRING -> JsonPrimitive(nextString().also {
                    require(it.length <= 256 && Charsets.UTF_8.newEncoder().canEncode(it))
                })
                else -> throw BackupError("Ungültiger JSON-Wert.")
            }
        }
    }
}

private fun Inventory.validateMappings() {
    val slots = bindings.associateBy { it.address }
    val assigned = assignments.associateBy { it.address }
    for (item in assignments) {
        require(validGroup(item.address))
        for (label in listOf(item.room, item.name)) {
            require(label.isNotBlank() && label.length <= 80 && label.none(Char::isISOControl))
        }
        // Observations may have been cleared or evicted. Check the persistent pair separately.
        if (item.type == FunctionType.OFFSET) {
            val profile = requireNotNull(item.profile)
            val room = requireNotNull(slots[item.address]).room
            val target = requireNotNull(assigned[profile.target])
            require(room.label == item.room && target.room == item.room &&
                target.type == FunctionType.SETPOINT && slots[target.address]?.room == room)
        }
    }
    for (group in groups) {
        val parts = group.lastSource.split('.')
        require(parts.size == 3 && parts.all { it.toIntOrNull()?.toString() == it } &&
            parts[0].toInt() in 0..15 && parts[1].toInt() in 0..15 && parts[2].toInt() in 0..255)
        require(group.lastSeen.none(Char::isISOControl) && group.count < Int.MAX_VALUE)
    }
}
