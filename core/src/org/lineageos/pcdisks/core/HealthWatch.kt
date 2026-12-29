package org.lineageos.pcdisks.core

/**
 * The daily health check: which disks it reads, the small history it keeps (one line per disk and day) and
 * when it warns. A disk warns once per status: again only when it gets worse (needs attention, then failing).
 */
object HealthWatch {
    /** Lines kept in the history file, about a year of one disk or a few months of several. */
    const val MAX_RECORDS = 400

    /** Buses whose disks report SMART or the NVMe log; memory cards, images and optical drives do not. */
    private val CHECKED_BUSES = setOf(Bus.NVME, Bus.SATA, Bus.USB, Bus.SCSI)

    /** How bad each status is; only these warn. */
    private val SEVERITY = mapOf(HealthStatus.WARNING to 1, HealthStatus.FAILING to 2)

    fun isChecked(disk: Disk): Boolean = disk.bus in CHECKED_BUSES && disk.hasMedia && !disk.isLoop && !disk.isOptical

    /** The same disk across boots and ports: its serial, else its model and name. */
    fun keyOf(disk: Disk, health: DiskHealth): String =
        health.serial.ifEmpty { disk.serial }.ifEmpty { "${health.model.ifEmpty { disk.model }}/${disk.name}" }

    /** Whether to warn now, given the status last warned about for this disk (null: never). */
    fun shouldWarn(status: HealthStatus, lastWarned: HealthStatus?): Boolean {
        val now = SEVERITY[status] ?: return false
        val before = lastWarned?.let { SEVERITY[it] } ?: 0
        return now > before
    }

    data class Record(val day: Long, val key: String, val status: HealthStatus, val lifeUsed: Int?, val temperature: Int?) {
        fun toLine(): String = listOf(day, key.replace(' ', '_'), status.wire, lifeUsed ?: "-", temperature ?: "-").joinToString(" ")

        companion object {
            fun parse(line: String): Record? {
                val fields = line.trim().split(' ')
                if (fields.size != 5) return null
                val day = fields[0].toLongOrNull() ?: return null
                return Record(day, fields[1], HealthStatus.fromWire(fields[2]), fields[3].toIntOrNull(), fields[4].toIntOrNull())
            }
        }
    }

    fun parseHistory(text: String): List<Record> = text.lineSequence().mapNotNull(Record::parse).toList()

    /** One record per disk and day (a later reading the same day replaces the earlier one), the newest kept. */
    fun appendRecord(history: List<Record>, record: Record): List<Record> {
        val key = record.key.replace(' ', '_')
        val kept = history.filterNot { it.day == record.day && it.key == key }
        return (kept + record.copy(key = key)).takeLast(MAX_RECORDS)
    }

    fun formatHistory(history: List<Record>): String = history.joinToString("") { it.toLine() + "\n" }
}
