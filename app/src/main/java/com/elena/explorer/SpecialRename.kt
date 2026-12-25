package com.elena.explorer

/**
 * "Special rename": the files of a folder (torrent names are long and messy) get the name of the folder plus the
 * season/episode part they already have, in the same style: Visionquest.S01E02.1080p.WEB.x265.mkv -> visionquest S01E02.mkv
 */
object SpecialRename {
    private val EP = Regex("(?i)(?<![a-z0-9])(s\\d{1,2}[ ._-]?e(?:p)?\\d{1,3}|\\d{1,2}x\\d{2,3})(?![a-z0-9])")
    /** No season: E1, Ep1, Ep.01, Episode 1 -> "Ep1" (digits kept as written). */
    private val EP_ONLY = Regex("(?i)(?<![a-z0-9])e(?:p(?:isode)?)?[ ._-]?(\\d{1,3})(?![a-z0-9])")
    private val VIDEO = setOf("mkv", "mp4", "avi", "mov", "m4v", "ts", "webm", "wmv", "flv", "mpg", "mpeg")
    private val SUBS = setOf("srt", "ass", "ssa", "vtt", "sub", "idx")
    private val LANG = Regex("(?i)[._ -](en|eng|ms|may|msa|ar|ara|id|ind|zh|chi|zho|fr|fre|fra|es|spa|de|ger|deu|ja|jpn|ko|kor|pt|por|ru|rus|hi|hin|th|tha|vi|vie|tr|tur|it|ita|nl|dut|pl|pol|forced|sdh)(?:[._ -]\\d{1,2})?$")

    class Plan(val from: String, val to: String, val oldName: String, val newName: String)

    /** New name for one file, or null when it has no season/episode part (or is not a video or subtitle). */
    fun newName(folderName: String, fileName: String): String? {
        val dot = fileName.lastIndexOf('.')
        if (dot <= 0) return null
        val ext = fileName.substring(dot + 1)
        val low = ext.lowercase()
        if (low !in VIDEO && low !in SUBS) return null
        val stem = fileName.substring(0, dot)
        val token = EP.find(stem)?.value
            ?: EP_ONLY.find(stem)?.groupValues?.get(1)?.let { "Ep$it" }
            ?: return null
        var lang = ""
        if (low in SUBS) lang = LANG.find(stem)?.value?.let { "." + it.substring(1) } ?: ""
        return "$folderName $token$lang.$ext"
    }

    /** Looks through the folders (3 levels deep) and lists what would be renamed. */
    fun plan(src: FileSource, folders: List<FEntry>): Pair<List<Plan>, Int> {
        val out = ArrayList<Plan>()
        var skipped = 0
        fun walk(dir: String, folderName: String, depth: Int) {
            val items = try { src.list(dir) } catch (e: Exception) { return }
            val taken = items.map { it.name.lowercase() }.toMutableSet()
            val groups = LinkedHashMap<String, MutableList<Pair<FEntry, String>>>()
            for (e in items) {
                if (e.dir) {
                    if (depth < 3) walk(e.path, folderName, depth + 1)
                    continue
                }
                val nn = newName(folderName, e.name)
                if (nn == null) {
                    skipped++
                    continue
                }
                if (nn == e.name) continue
                groups.getOrPut(nn.lowercase()) { ArrayList() }.add(Pair(e, nn))
            }
            for ((key, list) in groups) {
                val isSub = list[0].second.substringAfterLast('.').lowercase() in SUBS
                if (list.size == 1 && key !in taken) {
                    val (e, nn) = list[0]
                    taken.add(key)
                    out.add(Plan(e.path, joinPath(dir, nn), e.name, nn))
                } else if (isSub) {
                    // several subtitles for the same episode and language: eng.1.srt, eng.2.srt, eng.3.srt
                    var n = 0
                    for ((e, nn) in list) {
                        var cand: String
                        do {
                            n++
                            val d = nn.lastIndexOf('.')
                            cand = nn.substring(0, d) + "." + n + nn.substring(d)
                        } while (cand.lowercase() in taken)
                        taken.add(cand.lowercase())
                        out.add(Plan(e.path, joinPath(dir, cand), e.name, cand))
                    }
                } else {
                    skipped += list.size
                }
            }
        }
        folders.filter { it.dir }.forEach { walk(it.path, it.name, 0) }
        return Pair(out, skipped)
    }
}
