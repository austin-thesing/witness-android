package dev.witness.android

import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipInputStream
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BundleStoreTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun markersCannotInjectColumnsOrRows() {
        assertEquals("42.25,marker,A;B C D,é\n", eventLine(42.25, "marker", "A,B\nC\rD", "é"))
    }

    @Test fun warningsExplainWhatWasMissingAndKeepTheFullDiagnosis() {
        val meta = org.json.JSONObject().put("health", "WARN")
        val raw = "No depth saved. 202 depth images had no matching tracked pose."
        meta.put("health_issues", org.json.JSONArray(listOf(raw)))
        val folder = temp.newFolder("warning.witness")
        folder.writeManifest()
        val entry = Entry(folder, meta, 0)
        assertEquals("No depth · Camera timing mismatch", entry.issue)
        assertEquals(raw, entry.meta.getJSONArray("health_issues").getString(0))
        assertEquals("No depth maps saved", issueLabel("No depth samples were available"))
    }

    @Test fun zipFileNameStripsWitnessSuffix() {
        assertEquals("2026-12-31 16.20.08.123.zip", File("2026-12-31 16.20.08.123.witness").zipFileName())
        assertEquals("Test.zip", File("Test.witness").zipFileName())
        assertEquals("clip.zip", File("clip").zipFileName())
    }

    @Test fun exportHasOneRootAndMatchesManifest() {
        val dir = temp.newFolder("Test.witness")
        File(dir, "take").mkdirs()
        dir.resolve("take/frames.csv").writeText("abc")
        dir.resolve("take/camera.part").writeText("incomplete")
        dir.resolve(".DS_Store").writeText("ignored")
        repeat(2) { dir.writeManifest() }
        val manifest = dir.json("manifest.sha256.json")
        assertEquals(1, manifest.getInt("schema"))
        assertEquals(3L, manifest.getLong("total_bytes"))
        assertEquals(1, manifest.getJSONArray("files").length())
        val first = manifest.getJSONArray("files").getJSONObject(0)
        assertEquals("take/frames.csv", first.getString("path"))
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", first.getString("sha256"))

        val output = ByteArrayOutputStream()
        dir.exportZip(output)
        val actual = mutableMapOf<String, String>()
        ZipInputStream(output.toByteArray().inputStream()).use { zip ->
            while (true) {
                val file = zip.nextEntry ?: break
                actual[file.name] = zip.readBytes().decodeToString()
            }
        }
        assertEquals(setOf("Test.witness/take/frames.csv", "Test.witness/manifest.sha256.json"), actual.keys)
        assertEquals("abc", actual["Test.witness/take/frames.csv"])
        assertEquals(dir.resolve("manifest.sha256.json").readText(), actual["Test.witness/manifest.sha256.json"])
    }

    @Test fun interruptedRecordingIsVisibleAlongsideCompleteOne() {
        val root = temp.newFolder("Witness")
        val interrupted = root.resolve("03.witness").apply { mkdir() }
        interrupted.resolve("info.json").writeText("{")
        val normal = root.resolve("02.witness").apply { mkdir() }
        normal.resolve("info.json").writeText("""{"title":"Slate","health":"CLEAN","main_video":"take/back.mp4"}""")
        normal.resolve("take").mkdir()
        normal.resolve("take/back.mp4").writeText("abc")
        normal.writeManifest()
        root.resolve("ignore").mkdir()
        val library = readLibrary(root)
        assertEquals(2, library.size)
        assertEquals("INCOMPLETE", library.first().health)
        assertEquals("CLEAN", library.last().health)
        assertEquals("Slate", library.last().title)
        assertEquals("back.mp4", library.last().media?.name)
    }
}
