package com.pocketscope.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CsvExporterTest {

    @Test
    fun formatCsv_producesValidHeaderAndRelativeTimestamps() {
        val snap = SampleSnapshot(
            timestampsMs = longArrayOf(10_000L, 10_020L, 10_100L),
            raw = doubleArrayOf(9.81, 10.25, 9.50),
            filtered = doubleArrayOf(9.81, 9.95, 9.80)
        )

        val csv = CsvExporter.formatCsv(snap)
        val lines = csv.trim().lines()

        assertEquals(4, lines.size)
        assertEquals(CsvExporter.CSV_HEADER, lines[0])
        assertEquals("0,10000,0.0000,9.810000,9.810000", lines[1])
        assertEquals("1,10020,0.0200,10.250000,9.950000", lines[2])
        assertEquals("2,10100,0.1000,9.500000,9.800000", lines[3])
    }

    @Test
    fun formatCsv_emptySnapshotOutputsHeaderOnly() {
        val csv = CsvExporter.formatCsv(SampleSnapshot.EMPTY)
        assertTrue(csv.trim() == CsvExporter.CSV_HEADER)
    }
}
