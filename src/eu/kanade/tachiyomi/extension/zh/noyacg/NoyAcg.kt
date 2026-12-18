package eu.kanade.tachiyomi.extension.zh.noyacg

import android.app.Application
import android.content.SharedPreferences
import androidx.preference.EditTextPreference
import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.HttpSource
import okhttp3.CacheControl
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import rx.Observable
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * NoyAcg (noymanga.com) 图源
 *
 * 站点是 SPA + JSON API，所有接口都需要登录后的会话 Cookie（HttpOnly）。
 * 账号 / 密码在「扩展设置」中填写，插件会自动 POST /api/login 拿 Cookie，
 * 之后所有请求都走同源 /api/ 下的接口。
 */
class NoyAcg : HttpSource(), ConfigurableSource {

    override val name = "NoyAcg"
    override val lang = "zh"
    override val supportsLatest = true
    override val baseUrl = "https://noymanga.com"

    private val apiUrl = "$baseUrl/api"
    private val imgUrl = "https://img.noymanga.com"

    private val preferences: SharedPreferences by lazy {
        Injekt.get<Application>().getSharedPreferences("source_$id", 0x0000)
    }

    @Volatile
    private var loggedIn = false

    // 详情 JSON 内存缓存：详情页 + 章节列表共用一次请求
    private val detailCache = HashMap<Int, Pair<Long, JSONObject>>()

    // region 通用

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .set("User-Agent", UA)
        .set("Referer", "$baseUrl/")
        .set("Origin", baseUrl)

    private fun adultMode(): String = preferences.getString(PREF_ADULT, "both") ?: "both"

    private fun apiHeaders(adult: String = adultMode()): Headers {
        val builder = headers.newBuilder()
            .add("Accept", "application/json, text/plain, */*")
            .add("allow-adult", adult)
        preferences.getString(PREF_COOKIE, "").orEmpty().trim().takeIf { it.isNotEmpty() }?.let {
            builder.add("Cookie", it)
        }
        return builder.build()
    }

    @Synchronized
    private fun ensureLoggedIn() {
        if (loggedIn) return
        // 允许手动粘贴 Cookie 兜底（有些环境 CookieJar 不持久）
        if (preferences.getString(PREF_COOKIE, "").orEmpty().trim().isNotEmpty()) {
            loggedIn = true
            return
        }
        val user = preferences.getString(PREF_USER, "").orEmpty().trim()
        val pass = preferences.getString(PREF_PASS, "").orEmpty().trim()
        if (user.isEmpty() || pass.isEmpty()) {
            throw Exception("请先在 NoyAcg 扩展设置中填写账号与密码")
        }
        val body = FormBody.Builder().add("user", user).add("pass", pass).build()
        val request = Request.Builder()
            .url("$apiUrl/login")
            .headers(apiHeaders())
            .post(body)
            .build()
        val text = client.newCall(request).execute().use { it.body!!.string() }
        val json = runCatching { JSONObject(text) }.getOrNull()
        val status = when {
            json == null -> "error"
            json.optInt("status", -1) == 200 || json.optString("status") == "ok" -> "ok"
            else -> json.optString("status", "error")
        }
        when (status) {
            "ok" -> Unit
            "error" -> throw Exception("账号或密码错误")
            "danger" -> throw Exception("账号或密码包含不允许的字符")
            else -> throw Exception("登录失败：$status")
        }
        loggedIn = true
    }

    private fun call(request: Request): String {
        ensureLoggedIn()
        var text = client.newCall(request).execute().use { it.body!!.string() }
        if (text.contains("\"status\":\"login\"")) {
            loggedIn = false
            ensureLoggedIn()
            text = client.newCall(request).execute().use { it.body!!.string() }
        }
        return text
    }

    // endregion

    // region 列表解析

    private fun parseBook(o: JSONObject): SManga = SManga.create().apply {
        val bid = o.optInt("Bid", o.optInt("id", 0))
        val mode = o.optInt("Mode", o.optInt("mode", 0))
        val st = o.optInt("Status", o.optInt("status", 0))
        url = "/manga/$bid"
        title = o.optString("Bookname").ifEmpty { o.optString("name") }.trim()
        author = o.optString("Author").ifEmpty { o.optString("author") }.trim()
        artist = author
        thumbnail_url = "$imgUrl/$bid/m1.webp"
        status = if (mode == 0 || st == 1) SManga.COMPLETED else SManga.ONGOING
        genre = tagsOf(o)
    }

    private fun tagsOf(o: JSONObject): String {
        val set = LinkedHashSet<String>()
        o.optString("Ptag").split(' ').forEach { if (it.isNotBlank()) set.add(it.trim()) }
        o.optJSONArray("tags")?.let { arr ->
            for (i in 0 until arr.length()) {
                arr.optString(i).takeIf { it.isNotBlank() }?.let { set.add(it.trim()) }
            }
        }
        return set.joinToString(", ")
    }

    private fun descriptionOf(o: JSONObject): String {
        val desc = o.optString("Description").ifEmpty { o.optString("description") }.trim()
        if (desc.isNotEmpty()) return desc
        val sb = StringBuilder()
        val alias = o.optString("alias").trim()
        if (alias.isNotEmpty()) sb.append("别名：").append(alias).append('\n')
        val time = o.optLong("Time", o.optLong("time", 0))
        if (time > 0) {
            sb.append("上架：").append(SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(time * 1000))).append('\n')
        }
        sb.append("原作：").append(o.optString("Otag", o.optString("otag")).replace(' ', '、')).append('\n')
        sb.append("角色：").append(o.optString("Pname", o.optString("pname")).replace(' ', '、')).append('\n')
        sb.append("浏览：").append(o.optInt("Views", o.optInt("views", 0)))
            .append("  收藏：").append(o.optInt("Favorites", o.optInt("favorites", 0)))
        return sb.toString()
    }

    private fun parseListing(text: String, page: Int): MangasPage {
        val json = JSONObject(text)
        val arr: JSONArray = json.optJSONArray("info") ?: json.optJSONArray("data") ?: JSONArray()
        val mangas = (0 until arr.length()).map { parseBook(arr.getJSONObject(it)) }
        val total = json.optInt("len", json.optInt("count", 0))
        return MangasPage(mangas, mangas.isNotEmpty() && page * PAGE_SIZE < total)
    }

    private fun listPage(page: Int, sort: String): MangasPage {
        val form = FormBody.Builder()
            .add("page", page.toString())
            .add("sort", sort)
            .add("finished", "")
            .build()
        val request = Request.Builder()
            .url("$apiUrl/b1/booklist")
            .headers(apiHeaders())
            .post(form)
            .build()
        return parseListing(call(request), page)
    }

    private fun leaderboardPage(page: Int, type: String): MangasPage {
        val form = FormBody.Builder()
            .add("type", type)
            .add("page", page.toString())
            .build()
        // 设置里勾了「热门不显示 R18」时，排行榜单独用 allow-adult=false（服务端只返回全年龄）
        val adult = if (preferences.getBoolean(PREF_HIDE_HOT_ADULT, false)) "false" else adultMode()
        val request = Request.Builder()
            .url("$apiUrl/readLeaderboard")
            .headers(apiHeaders(adult))
            .post(form)
            .build()
        return parseListing(call(request), page)
    }

    // endregion

    // region 详情 / 章节

    private fun bookJson(id: Int): JSONObject {
        synchronized(detailCache) {
            detailCache[id]?.let { (time, json) ->
                if (System.currentTimeMillis() - time < DETAIL_CACHE_TTL) return json
            }
        }
        val json = JSONObject(
            call(Request.Builder().url("$apiUrl/v4/book/$id?comment=false").headers(apiHeaders()).build()),
        )
        synchronized(detailCache) {
            if (detailCache.size >= 24) detailCache.clear()
            detailCache[id] = System.currentTimeMillis() to json
        }
        return json
    }

    private fun chapterListOf(id: Int): List<SChapter> {
        val json = bookJson(id)
        val chaptersObj = json.optJSONObject("chapters")
        val data = chaptersObj?.optJSONObject("data")
        val categories = chaptersObj?.optJSONArray("categories")

        val catNames = HashMap<Int, String>()
        categories?.let { arr ->
            for (i in 0 until arr.length()) {
                val c = arr.optJSONObject(i) ?: continue
                catNames[c.optInt("id")] = c.optString("name")
            }
        }

        val out = ArrayList<SChapter>()
        if (data != null) {
            val keys = data.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val arr = data.optJSONArray(key) ?: continue
                val catName = catNames[key.toIntOrNull() ?: -1]
                for (i in 0 until arr.length()) {
                    val c = arr.getJSONObject(i)
                    val cid = c.optInt("id")
                    val count = c.optInt("count", 0)
                    out.add(
                        SChapter.create().apply {
                            url = "/reader/$id/$cid?count=$count"
                            name = c.optString("name").ifEmpty { "第${cid}话" } +
                                if (count > 0) "（${count}P）" else ""
                            chapter_number = (i + 1).toFloat()
                            date_upload = c.optLong("created_at", 0) * 1000
                            scanlator = catName
                        },
                    )
                }
            }
        }

        // Mode 0 的单卷本没有章节列表，整本当一章
        if (out.isEmpty()) {
            val len = json.optJSONObject("book")?.optJSONObject("info")?.optInt("Len", 0) ?: 0
            out.add(
                SChapter.create().apply {
                    url = "/reader/$id/0?count=$len"
                    name = "本篇"
                    chapter_number = 1f
                    date_upload = 0L
                },
            )
        }
        return out
    }

    private fun pagesOf(chapter: SChapter): List<Page> {
        val match = READER_REGEX.find(chapter.url) ?: throw Exception("无效的章节地址：${chapter.url}")
        val bid = match.groupValues[1]
        val cid = match.groupValues[2]
        // 章节列表里已经带了页数（?count=N），正常情况不用再打一次接口
        var count = COUNT_REGEX.find(chapter.url)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        if (count <= 0) {
            val json = JSONObject(
                call(
                    Request.Builder()
                        .url("$apiUrl/v4/book/detail/$bid/$cid")
                        .headers(apiHeaders())
                        .build(),
                ),
            )
            count = json.optJSONObject("data")?.optInt("count", 0) ?: 0
        }
        if (count <= 0) throw Exception("该章节没有可读图片")
        // Mode 0（单卷本，cid=0）：https://img.noymanga.com/{bid}/{n}.webp
        // Mode 1（多章节）：https://img.noymanga.com/{bid}/{cid}/{n}.webp
        val single = cid == "0"
        return (1..count).map { n ->
            val url = if (single) "$imgUrl/$bid/$n.webp" else "$imgUrl/$bid/$cid/$n.webp"
            Page(n - 1, url = url)
        }
    }

    // endregion

    // region HttpSource 入口

    override fun popularMangaRequest(page: Int): Request = throw UnsupportedOperationException("不使用")

    override fun popularMangaParse(response: Response): MangasPage = throw UnsupportedOperationException("不使用")

    override fun latestUpdatesRequest(page: Int): Request = throw UnsupportedOperationException("不使用")

    override fun latestUpdatesParse(response: Response): MangasPage = throw UnsupportedOperationException("不使用")

    override fun searchMangaRequest(page: Int, query: String, filters: FilterList): Request =
        throw UnsupportedOperationException("不使用")

    override fun searchMangaParse(response: Response): MangasPage = throw UnsupportedOperationException("不使用")

    override fun mangaDetailsParse(response: Response): SManga = throw UnsupportedOperationException("不使用")

    override fun chapterListParse(response: Response): List<SChapter> = throw UnsupportedOperationException("不使用")

    override fun pageListParse(response: Response): List<Page> = throw UnsupportedOperationException("不使用")

    override fun imageUrlParse(response: Response): String = response.request.url.toString()

    // img.noymanga.com 会校验 Referer，缺了直接 403
    // 同时让同一张图尽量走 OkHttp 磁盘缓存（回翻、重进章节不用重新下）
    override fun imageRequest(page: Page): Request = Request.Builder()
        .url(page.url)
        .tag(page)
        .headers(headers)
        .cacheControl(
            CacheControl.Builder()
                .maxAge(IMAGE_CACHE_MAX_AGE, TimeUnit.DAYS)
                .build(),
        )
        .build()

    override fun fetchPopularManga(page: Int): Observable<MangasPage> = Observable.fromCallable {
        leaderboardPage(page, preferences.getString(PREF_LEADERBOARD, "day") ?: "day")
    }

    override fun fetchLatestUpdates(page: Int): Observable<MangasPage> = Observable.fromCallable {
        listPage(page, "new")
    }

    override fun fetchSearchManga(page: Int, query: String, filters: FilterList): Observable<MangasPage> =
        Observable.fromCallable {
            val mode = (filters.find { it is SearchTypeFilter } as? SearchTypeFilter)?.state ?: 0
            val sort = (filters.find { it is SortFilter } as? SortFilter)?.state ?: 0
            val finished = (filters.find { it is StatusFilter } as? StatusFilter)?.state ?: 0
            val selectedTags = filters
                .filterIsInstance<TagGroup>()
                .flatMap { it.state }
                .filter { it.isIncluded() }
                .map { it.name }
            val useTag = selectedTags.isNotEmpty()
            val age = (filters.find { it is AgeFilter } as? AgeFilter)?.state ?: 0
            val adult = when (age) {
                1 -> "false"
                2 -> "true"
                else -> adultMode()
            }
            val form = FormBody.Builder()
                .add("value", if (useTag) selectedTags.joinToString(" ") else query)
                .add("mode", if (useTag) "tag" else arrayOf("default", "tag", "author")[mode.coerceIn(0, 2)])
                .add("sort", arrayOf("", "views", "favorites", "rating")[sort.coerceIn(0, 3)])
                .add("type", "book")
                .add("page", page.toString())
                .add("finished", arrayOf("", "false", "true")[finished.coerceIn(0, 2)])
                .build()
            val request = Request.Builder()
                .url("$apiUrl/v4/search/fetch")
                .headers(apiHeaders(adult))
                .post(form)
                .build()
            parseListing(call(request), page)
        }

    override fun fetchMangaDetails(manga: SManga): Observable<SManga> = Observable.fromCallable {
        val id = mangaIdOf(manga.url)
        val info = bookJson(id).optJSONObject("book")?.optJSONObject("info")
            ?: throw Exception("无法读取漫画详情")
        parseBook(info).also {
            it.description = descriptionOf(info)
            it.initialized = true
        }
    }

    override fun fetchChapterList(manga: SManga): Observable<List<SChapter>> = Observable.fromCallable {
        chapterListOf(mangaIdOf(manga.url))
    }

    override fun fetchPageList(chapter: SChapter): Observable<List<Page>> = Observable.fromCallable {
        pagesOf(chapter)
    }

    // endregion

    // region 设置

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        EditTextPreference(screen.context).apply {
            key = PREF_USER
            title = "账号"
            summary = "用户名或邮箱"
            setDefaultValue("")
        }.also(screen::addPreference)

        EditTextPreference(screen.context).apply {
            key = PREF_PASS
            title = "密码"
            summary = "用于自动登录（保存在本机）"
            setDefaultValue("")
        }.also(screen::addPreference)

        EditTextPreference(screen.context).apply {
            key = PREF_COOKIE
            title = "手动 Cookie（可选）"
            summary = "留空则用账号密码登录；若总是登录失败，可粘贴浏览器里的 Cookie"
            setDefaultValue("")
        }.also(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_ADULT
            title = "内容类型"
            summary = "%s"
            entries = arrayOf("仅全年齢", "仅 R18", "全部")
            entryValues = arrayOf("false", "true", "both")
            setDefaultValue("both")
        }.also(screen::addPreference)

        SwitchPreferenceCompat(screen.context).apply {
            key = PREF_HIDE_HOT_ADULT
            title = "热门榜不显示 R18"
            summary = "开启后「热门」（阅读排行榜）只返回全年齢内容"
            setDefaultValue(false)
        }.also(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_LEADERBOARD
            title = "热门榜"
            summary = "%s"
            entries = arrayOf("日榜", "周榜", "月榜")
            entryValues = arrayOf("day", "week", "month")
            setDefaultValue("day")
        }.also(screen::addPreference)
    }

    // endregion

    // region 过滤条件

    override fun getFilterList(): FilterList = FilterList(
        AgeFilter(),
        TagGroup("主题类型", TAGS_THEME),
        TagGroup("内容特性", TAGS_FEATURE),
        TagGroup("属性/关系", TAGS_CONTENT),
        TagGroup("相关作品", TAGS_WORKS),
        SearchTypeFilter(),
        SortFilter(),
        StatusFilter(),
    )

    /** 一级栏目 → 二级标签（勾选=包含，可多选；站点不支持排除，排除状态会被忽略） */
    class TagGroup(name: String, tags: List<String>) :
        Filter.Group<TagTriState>(name, tags.map { TagTriState(it) })

    class TagTriState(name: String) : Filter.TriState(name)

    /** 年龄分级：覆盖请求头 allow-adult */
    class AgeFilter :
        Filter.Select<String>("年龄分级", arrayOf("按扩展设置", "仅全年齢", "仅 R18"))

    class SearchTypeFilter :
        Filter.Select<String>("类型", arrayOf("预设", "标签", "作者"))

    class SortFilter :
        Filter.Select<String>("排序方式", arrayOf("时间", "阅读", "收藏", "评分"))

    class StatusFilter :
        Filter.Select<String>("完结状态", arrayOf("全部", "连载中", "已完结"))

    // endregion

    companion object {
        private const val PAGE_SIZE = 20
        private const val DETAIL_CACHE_TTL = 5 * 60 * 1000L
        private const val IMAGE_CACHE_MAX_AGE = 7
        private val COUNT_REGEX = Regex("[?&]count=(\\d+)")
        private const val UA =
            "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.0 Mobile/15E148 Safari/604.1"
        private const val PREF_USER = "username"
        private const val PREF_PASS = "password"
        private const val PREF_COOKIE = "cookie"
        private const val PREF_ADULT = "adult"
        private const val PREF_LEADERBOARD = "leaderboard"
        private const val PREF_HIDE_HOT_ADULT = "hide_hot_adult"
        private val READER_REGEX = Regex("/reader/(\\d+)/(\\d+)")

        // 二级标签均实测过 mode=tag 有结果（站点主标签来自 POST /api/bigtaglist，作品类为手动验证）
        val TAGS_THEME = listOf(
            "純愛", "戀愛", "後宮", "校園", "百合", "治癒", "日常", "搞笑", "四格", "音樂",
            "奇幻", "科幻", "懸疑", "動作", "熱血", "原創",
        )
        val TAGS_FEATURE = listOf(
            "全彩", "無修正", "單行本", "巨乳", "重口", "束縛", "調教", "催眠",
        )
        val TAGS_CONTENT = listOf(
            "NTR", "強姦", "蘿莉", "偽娘", "扶她", "姐妹", "性轉換",
        )
        val TAGS_WORKS = listOf(
            "原神", "絕區零", "崩壞", "星穹鐵道", "蔚藍檔案", "明日方舟", "東方", "偶像大師",
            "Fate", "初音", "孤獨搖滾", "迷宮飯", "賽馬娘", "英雄聯盟", "寶可夢", "死神",
        )
    }
}

private fun mangaIdOf(url: String): Int =
    Regex("/(\\d+)/?$").find(url)?.groupValues?.get(1)?.toIntOrNull()
        ?: url.filter { it.isDigit() }.toIntOrNull()
        ?: throw Exception("无法解析漫画 ID：$url")
