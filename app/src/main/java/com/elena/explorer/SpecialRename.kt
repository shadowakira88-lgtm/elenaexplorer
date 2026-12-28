package com.elena.explorer

/**
 * "Special rename": the files of a folder (torrent names are long and messy) get the name of the folder plus a clean
 * season/episode part: Visionquest.S1E2.1080p.WEB.x265.mkv -> "visionquest S01E02.mkv". Subtitles follow the same way.
 * - a season is always written with two digits (S01, S02 ...)
 * - a file with an episode but no season becomes "Ep1" (digits as written), unless the folder has seasons but no season 1:
 *   then it is season 1 (S01E05)
 * "Special rename 2" lets the user pick the season and the first episode by hand ([plan2]).
 */
object SpecialRename {
    private val SE = Regex("(?i)(?<![a-z0-9])s(\\d{1,2})[ ._-]?e(?:p)?(\\d{1,3})(?![a-z0-9])")
    private val WORDS = Regex("(?i)(?<![a-z0-9])(?:season|musim)[ ._-]*(\\d{1,2})[ ._,\\-\\[\\]()]*(?:episode|episod|ep|e)[ ._-]*(\\d{1,3})(?![a-z0-9])")
    private val X = Regex("(?i)(?<![a-z0-9])(\\d{1,2})x(\\d{2,3})(?![a-z0-9])")
    private val EP_ONLY = Regex("(?i)(?<![a-z0-9])(?:episode|episod|ep|e)[ ._-]?(\\d{1,3})(?![a-z0-9])")
    private val VIDEO = setOf("mkv", "mp4", "avi", "mov", "m4v", "ts", "webm", "wmv", "flv", "mpg", "mpeg")
    private val SUBS = setOf("srt", "ass", "ssa", "vtt", "sub", "idx")
    private val LANG = Regex("(?i)[._ -](en|eng|ms|may|msa|ar|ara|id|ind|zh|chi|zho|fr|fre|fra|es|spa|de|ger|deu|ja|jpn|ko|kor|pt|por|ru|rus|hi|hin|th|tha|vi|vie|tr|tur|it|ita|nl|dut|pl|pol|forced|sdh)(?:[._ -]\\d{1,2})?$")

    /** [ask] = the folder has seasons but no season 1 and also files without a season: the user must say whether those are season 1. */
    class Result(val plans: List<Plan>, val skipped: Int, val ask: Boolean = false)

    class Plan(val from: String, val to: String, val oldName: String, val newName: String)

    /** season (null when the file has none), episode, episode digits as written */
    private class Tok(val season: Int?, val ep: Int, val digits: String)

    private fun parse(stem: String): Tok? {
        SE.find(stem)?.let { return Tok(it.groupValues[1].toInt(), it.groupValues[2].toInt(), it.groupValues[2]) }
        WORDS.find(stem)?.let { return Tok(it.groupValues[1].toInt(), it.groupValues[2].toInt(), it.groupValues[2]) }
        X.find(stem)?.let { return Tok(it.groupValues[1].toInt(), it.groupValues[2].toInt(), it.groupValues[2]) }
        EP_ONLY.find(stem)?.let { return Tok(null, it.groupValues[1].toInt(), it.groupValues[1]) }
        return null
    }

    private fun se(season: Int, ep: Int) = "S%02dE%02d".format(season, ep)

    private fun ext(name: String): String = name.substringAfterLast('.', "").lowercase()

    /** New name for one file, or null when it has no episode (or is not a video or subtitle). [defaultSeason] is used for files that have none. */
    fun newName(folderName: String, fileName: String, defaultSeason: Int? = null): String? {
        val dot = fileName.lastIndexOf('.')
        if (dot <= 0) return null
        val e = fileName.substring(dot + 1)
        val low = e.lowercase()
        if (low !in VIDEO && low !in SUBS) return null
        val stem = fileName.substring(0, dot)
        val t = parse(stem) ?: return null
        val token = when {
            t.season != null -> se(t.season, t.ep)
            defaultSeason != null -> se(defaultSeason, t.ep)
            else -> "Ep" + t.digits
        }
        var lang = ""
        if (low in SUBS) lang = LANG.find(stem)?.value?.let { "." + it.substring(1) } ?: ""
        return "$folderName $token$lang.$e"
    }

    /** Looks through the folders (3 levels deep) and lists what would be renamed. */
    fun plan(src: FileSource, folders: List<FEntry>, assumeS1: Boolean?): Result {
        val out = ArrayList<Plan>()
        var skipped = 0
        for (root in folders.filter { it.dir }) {
            // pass 1: every file of this folder tree, and which seasons it has
            val all = ArrayList<Pair<String, FEntry>>() // directory, file
            val listed = HashMap<String, Set<String>>()
            fun collect(dir: String, depth: Int) {
                val items = try { src.list(dir) } catch (e: Exception) { return }
                listed[dir] = items.map { it.name.lowercase() }.toSet()
                for (e in items) {
                    if (e.dir) { if (depth < 3) collect(e.path, depth + 1) } else all.add(Pair(dir, e))
                }
            }
            collect(root.path, 0)
            val seasons = all.mapNotNull { (_, e) ->
                val d = e.name.lastIndexOf('.')
                if (d <= 0 || (ext(e.name) !in VIDEO && ext(e.name) !in SUBS)) null else parse(e.name.substring(0, d))?.season
            }.toSet()
            // seasons exist but not season 1: the files without a season are season 1
            val noSeasonFiles = all.any { (_, e) ->
                val d = e.name.lastIndexOf('.')
                d > 0 && (ext(e.name) in VIDEO || ext(e.name) in SUBS) && parse(e.name.substring(0, d))?.let { it.season == null } == true
            }
            val needAsk = seasons.isNotEmpty() && 1 !in seasons && noSeasonFiles
            if (needAsk && assumeS1 == null) return Result(emptyList(), 0, true)
            val defSeason = if (needAsk && assumeS1 == true) 1 else null

            // pass 2: new names, per directory, several subtitles of one episode get .1 .2 .3
            val groups = LinkedHashMap<String, MutableList<Triple<String, FEntry, String>>>() // dir|newname -> (dir, file, newname)
            for ((dir, e) in all) {
                val nn = newName(root.name, e.name, defSeason)
                if (nn == null) { skipped++; continue }
                if (nn.equals(e.name, ignoreCase = true)) continue
                groups.getOrPut(dir + "|" + nn.lowercase()) { ArrayList() }.add(Triple(dir, e, nn))
            }
            val taken = HashMap<String, MutableSet<String>>()
            for ((key, list) in groups) {
                val dir = list[0].first
                val tk = taken.getOrPut(dir) { (listed[dir] ?: emptySet()).toMutableSet() }
                val isSub = ext(list[0].third) in SUBS
                if (list.size == 1 && list[0].third.lowercase() !in tk) {
                    val (_, e, nn) = list[0]
                    tk.add(nn.lowercase())
                    out.add(Plan(e.path, joinPath(dir, nn), e.name, nn))
                } else if (isSub) {
                    var n = 0
                    for ((_, e, nn) in list) {
                        var cand: String
                        do {
                            n++
                            val d = nn.lastIndexOf('.')
                            cand = nn.substring(0, d) + "." + n + nn.substring(d)
                        } while (cand.lowercase() in tk)
                        tk.add(cand.lowercase())
                        out.add(Plan(e.path, joinPath(dir, cand), e.name, cand))
                    }
                } else {
                    skipped += list.size
                }
            }
        }
        return Result(out, skipped)
    }

    /**
     * "Special rename 2": the chosen videos (or the videos inside a chosen folder) become "<folder> S02E05.mkv", "... S02E06.mkv" ...
     * in name order, starting at [startEp] of [season]. Subtitles that belong to a video (same name start) are renamed with it.
     */
    fun plan2(src: FileSource, sel: List<FEntry>, season: Int, startEp: Int): Pair<List<Plan>, Int> {
        val byDir = LinkedHashMap<String, MutableList<FEntry>>()
        for (e in sel) {
            if (e.dir) {
                val kids = try { src.list(e.path) } catch (x: Exception) { emptyList() }
                kids.filter { !it.dir && ext(it.name) in VIDEO }.forEach { byDir.getOrPut(e.path) { ArrayList() }.add(it) }
            } else if (ext(e.name) in VIDEO) {
                byDir.getOrPut(parentOf(e.path) ?: "") { ArrayList() }.add(e)
            }
        }
        val out = ArrayList<Plan>()
        var skipped = 0
        for ((dir, vids0) in byDir) {
            val vids = vids0.distinctBy { it.path }.sortedBy { it.name.lowercase() }
            val items = try { src.list(dir) } catch (x: Exception) { emptyList() }
            val tk = items.map { it.name.lowercase() }.toMutableSet()
            val folder = nameOf(dir)
            vids.forEachIndexed { i, v ->
                val base = "$folder ${se(season, startEp + i)}"
                val stem = v.name.substringBeforeLast('.')
                val vn = base + "." + v.name.substringAfterLast('.')
                if (vn != v.name) {
                    if (vn.lowercase() in tk) skipped++ else {
                        tk.add(vn.lowercase())
                        out.add(Plan(v.path, joinPath(dir, vn), v.name, vn))
                    }
                }
                for (s in items) {
                    if (s.dir || ext(s.name) !in SUBS) continue
                    if (!s.name.lowercase().startsWith(stem.lowercase())) continue
                    val rest = s.name.substring(stem.length, s.name.lastIndexOf('.')) // ".eng", ".en.forced", "" ...
                    if (rest.isNotEmpty() && rest[0] != '.' && rest[0] != ' ' && rest[0] != '_' && rest[0] != '-') continue
                    val sn = base + rest + "." + ext(s.name)
                    if (sn == s.name) continue
                    if (sn.lowercase() in tk) { skipped++; continue }
                    tk.add(sn.lowercase())
                    out.add(Plan(s.path, joinPath(dir, sn), s.name, sn))
                }
            }
        }
        return Pair(out, skipped)
    }
}
