package de.cekay.mertenknx.learning

import de.cekay.mertenknx.control.ControlState
import de.cekay.mertenknx.control.RoomBinding
import de.cekay.mertenknx.control.climateDiagnosis

internal fun Inventory.summary() =
    "${groups.size} beobachtet · ${assignments.size} Funktionen · ${bindings.size} Raumplätze"

private fun Assignment.description() = "$room / $name (${type.label})" +
    (profile?.let { " · ${it.source} → ${it.target}, Basis ${it.base / 10.0} °C" } ?: "")

private fun RoomBinding.place() = "${room.label} / ${slot.label}"

// Use the same precedence as the dashboard, including incomplete controller mappings.
private fun List<RoomBinding>.controllerWarning(): String? {
    val diagnosis = ControlState(bindings = this).climateDiagnosis()
    if (!diagnosis.controllerConflict) return null
    val ignored = diagnosis.target.ignored + diagnosis.offset.ignored
    return "Gemeinsame Temperaturzone nutzt ${diagnosis.controller?.label}. " +
        "Verdeckt werden " + ignored.joinToString { "${it.place()} (${it.address})" }
}

/** Built once off the UI thread. The confirmation never reopens the external document. */
internal class RestorePreview(val before: LearningState, val backup: InventoryBackup) {
    val local = Inventory(before.groups, before.assignments, before.permissions, before.bindings)
    val incoming = backup.inventory
    val replacementWarning = incoming.bindings.controllerWarning()
    val conflicts: List<String>
    val additions: List<String>
    val removals: List<String>
    val changedGroups: Int
    val merged: Inventory?

    init {
        require(before.gateway != null && !before.active && !before.loading)
        require(backup.matches(before.gateway))
        val problems = mutableListOf<String>()
        val added = mutableListOf<String>()
        val removed = mutableListOf<String>()
        val existing = local.assignments.associateBy { it.address }
        val bySlot = local.bindings.associateBy { it.room to it.slot }
        val byAddress = local.bindings.associateBy { it.address }
        val groups = local.groups.associateBy { it.address }
        val newGroups = incoming.groups.filter { it.address !in groups }
        changedGroups = incoming.groups.count { it.address in groups && groups[it.address] != it }
        val newItems = incoming.assignments.filter { item ->
            val old = existing[item.address]
            if (old == null) added += "${item.address} · ${item.description()}"
            else if (old != item) problems += "${item.address} · ${old.description()} → ${item.description()}"
            old == null
        }
        val newBindings = incoming.bindings.filter { item ->
            val old = bySlot[item.room to item.slot]
            val bound = byAddress[item.address]
            if (old != null && old != item) problems += "${item.place()} · ${old.address} → ${item.address}"
            if (bound != null && bound != item) problems += "${item.address} · ${bound.place()} → ${item.place()}"
            if (old == null && bound == null) added += "${item.place()} · ${item.address}"
            old == null && bound == null
        }
        val kept = incoming.assignments.map { it.address }.toSet()
        local.assignments.filterNot { it.address in kept }.forEach { removed += "${it.address} · ${it.description()}" }
        (local.bindings - incoming.bindings.toSet()).forEach { removed += "${it.place()} · ${it.address}" }
        val keptGroups = incoming.groups.map { it.address }.toSet()
        val dropped = groups.keys - keptGroups
        if (dropped.isNotEmpty()) removed += "${dropped.size} Beobachtungen · ${dropped.joinToString()}"
        if (newGroups.isNotEmpty()) added += "${newGroups.size} Beobachtungen · ${newGroups.joinToString { it.address }}"
        if (groups.size + newGroups.size > LearningEngine.MAX_GROUPS) problems += "Mehr als 512 Beobachtungen."
        if (existing.size + newItems.size > InventoryBackup.MAX_ASSIGNMENTS) problems += "Zu viele Funktionen."
        if (before.storageError != null) problems += "Lokaler Speicherfehler. Bestand vor dem Ersetzen prüfen."
        if (problems.isEmpty()) {
            val warning = (local.bindings + newBindings).controllerWarning()
            if (warning != null && warning != local.bindings.controllerWarning()) problems += warning
        }
        conflicts = problems
        additions = added
        removals = removed
        // Never sum counters from two snapshots or evict local observations to make room.
        merged = if (problems.isEmpty()) Inventory(
            local.groups + newGroups, local.assignments + newItems, bindings = local.bindings + newBindings
        ).withoutApprovals() else null
    }

    fun confirmed(current: LearningState, replace: Boolean): Inventory {
        if (current !== before) throw BackupError("Bestand oder Schnittstelle geändert. Datei erneut prüfen.")
        val result = if (replace) incoming else merged ?: throw BackupError("Konflikte verhindern das Ergänzen.")
        return result.withoutApprovals()
    }
}
