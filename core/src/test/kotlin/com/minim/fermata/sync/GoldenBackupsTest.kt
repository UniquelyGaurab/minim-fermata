package com.minim.fermata.sync

import com.minim.fermata.Fermata
import com.minim.fermata.backup.Jsonl
import com.minim.fermata.log.Event
import com.minim.fermata.log.InMemoryEventStore
import com.minim.fermata.log.MINUTE
import com.minim.fermata.log.EventBody
import com.minim.fermata.log.track
import java.io.File
import java.nio.file.Files
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Backup compatibility against real files on disk (src/test/resources/golden), written once by
 * the backup code that shipped: a format-1 `.minim` file (Minim 6.1.1 and older) and a format-2
 * chain, a base plus one piece (Minim 6.2.0 to 7.x). Every later version must still restore and
 * merge them to exactly the events in `expected-*.jsonl.gz`.
 *
 * The other backup tests write their files with the code under test, so a change to both the
 * writer and the reader would pass them. These files never change: if this test fails, phones
 * with backups made by the shipped versions would lose data. Fix the code, never the files.
 *
 * The files were made with FERMATA_WRITE_GOLDEN=<dir> ./gradlew :core:test --tests '*GoldenBackupsTest*'
 * (see [writeGolden]). Don't run that again unless a new format ships: add new files next to
 * these for it, and keep the old ones.
 */
class GoldenBackupsTest {
    private class FixedClock(var now: Long) : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId?): Clock = this
        override fun instant(): Instant = Instant.ofEpochMilli(now)
    }

    private val clock = FixedClock(1_795_000_000_000L)
    private val dir: File = Files.createTempDirectory("golden").toFile()

    @AfterTest
    fun cleanup() {
        dir.deleteRecursively()
    }

    private fun fermata(device: String) = Fermata(InMemoryEventStore(), device, clock, ZoneOffset.UTC)

    private fun resource(name: String): ByteArray =
        requireNotNull(javaClass.getResourceAsStream("/golden/$name")) { "missing test file golden/$name" }.use { it.readBytes() }

    private fun expected(name: String): List<Event> = Jsonl.decodeGzip(resource(name))

    /** A backup folder holding copies of the named golden files. */
    private fun folderWith(vararg names: String): BackupFolder {
        for (n in names) File(dir, n).writeBytes(resource(n))
        return FileBackupFolder(dir)
    }

    private fun restoreOnFreshPhone(folder: BackupFolder, device: String): Fermata {
        val c = fermata("goldenRestorer")
        val backups = FolderBackups(c, InMemoryBackupStateStore(), clock = clock)
        val info = backups.list(folder).first { it.deviceId == device }
        assertIs<RestoreResult.Success>(backups.restore(folder, info), "restore of ${info.fileName}")
        return c
    }

    @Test
    fun `a format-1 minim backup from 6_1_1 still restores to exactly its events`() {
        val want = expected("expected-format1.jsonl.gz")
        assertTrue(want.size > 100, "the golden history has events (${want.size})")
        val got = restoreOnFreshPhone(folderWith(F1), "goldenOld").events()
        assertEquals(want, got)
    }

    @Test
    fun `a format-2 base and piece still restore to exactly their events`() {
        val want = expected("expected-format2.jsonl.gz")
        assertTrue(want.size > 100, "the golden history has events (${want.size})")
        val got = restoreOnFreshPhone(folderWith(F2_BASE, F2_PIECE), "goldenNew").events()
        assertEquals(want, got)
    }

    @Test
    fun `both formats still merge into a phone, and merging again adds nothing`() {
        val folder = folderWith(F1, F2_BASE, F2_PIECE)
        val phone = fermata("goldenMerger")
        val backups = FolderBackups(phone, InMemoryBackupStateStore(), clock = clock)
        backups.mergeFromFolder(folder)
        val want = (expected("expected-format1.jsonl.gz") + expected("expected-format2.jsonl.gz"))
            .distinctBy { it.id }.sortedWith(Event.ORDER)
        assertEquals(want, phone.events())
        assertEquals(0, backups.mergeFromFolder(folder).eventsAdded)
    }

    /** Writes the golden files with the shipped writers. Runs only with FERMATA_WRITE_GOLDEN set. */
    @Test
    fun writeGolden() {
        val out = System.getenv("FERMATA_WRITE_GOLDEN")?.let(::File) ?: return
        out.mkdirs()
        val work = FileBackupFolder(dir)

        val old = fermata("goldenOld")
        old.restore(RealisticHistory.generate(400, seed = 11, device = "goldenOld"))
        Format1Backups(old, InMemoryBackupStateStore(), clock = clock).backUp(work)
        File(out, "expected-format1.jsonl.gz").writeBytes(Jsonl.encodeGzip(old.events()))

        val new = fermata("goldenNew")
        new.restore(RealisticHistory.generateLean(400, seed = 12, device = "goldenNew"))
        val nb = FolderBackups(new, InMemoryBackupStateStore(), clock = clock)
        nb.backUp(work)
        clock.now += MINUTE
        new.record(EventBody.Play(track("golden-1", "Golden Artist"), 180_000))
        new.record(EventBody.Like(com.minim.fermata.log.Subject.Track(track("golden-1", "Golden Artist"))))
        nb.backUp(work)
        File(out, "expected-format2.jsonl.gz").writeBytes(Jsonl.encodeGzip(new.events()))

        for (f in dir.listFiles()!!) if (f.isFile) f.copyTo(File(out, f.name), overwrite = true)
    }

    private companion object {
        const val F1 = "minim-goldenOld-latest.minim"
        const val F2_BASE = "minim-goldenNew-g001-base.fermata"
        const val F2_PIECE = "minim-goldenNew-g001-p0001.fermata"
    }
}
