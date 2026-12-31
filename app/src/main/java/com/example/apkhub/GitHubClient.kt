package com.example.apkhub

import android.util.Base64
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/** عميل بسيط لـ GitHub REST API. كل الدوال متزامنة: استدعها من خيط IO. */
class GitHubClient(private val token: String, private val owner: String) {

    private val http = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(120, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()
    private val api = "https://api.github.com"
    private val jsonType = "application/json; charset=utf-8".toMediaType()

    private fun builder(url: String) = Request.Builder().url(url)
        .header("Authorization", "Bearer $token")
        .header("Accept", "application/vnd.github+json")
        .header("X-GitHub-Api-Version", "2022-11-28")

    /** يعيد المحاولة عند أخطاء الشبكة المؤقتة و5xx و429 (مع فاصل يتزايد). */
    private fun send(req: Request): Pair<Int, String> {
        var lastError: Exception? = null
        for (attempt in 1..5) {
            try {
                val (code, body) = http.newCall(req).execute().use { it.code to (it.body?.string() ?: "") }
                if (code != 429 && code < 500) return code to body
                lastError = IllegalStateException("GitHub $code")
            } catch (e: IOException) {
                lastError = e
            }
            if (attempt < 5) Thread.sleep(2000L * attempt)
        }
        throw IllegalStateException("انقطع الاتصال بـ GitHub بعد عدة محاولات: ${lastError?.message}")
    }

    private fun get(path: String) = send(builder(api + path).get().build())

    private fun post(path: String, body: JSONObject) =
        send(builder(api + path).post(body.toString().toRequestBody(jsonType)).build())

    private fun patch(path: String, body: JSONObject) =
        send(builder(api + path).patch(body.toString().toRequestBody(jsonType)).build())

    private fun msg(body: String): String =
        runCatching { JSONObject(body).optString("message") }.getOrNull()
            ?.takeIf { it.isNotBlank() } ?: body.take(120)

    private fun fail(text: String): Nothing = throw IllegalStateException(text)

    /** ينشئ المستودع (خاص) إن لم يكن موجودًا، ويعيد اسم الفرع الافتراضي. */
    fun ensureRepo(repo: String, isPublic: Boolean, isOrg: Boolean): String {
        val (code, body) = get("/repos/$owner/$repo")
        if (code == 200) return JSONObject(body).getString("default_branch")
        if (code != 404) fail("GitHub $code: ${msg(body)}")
        val createPath = if (isOrg) "/orgs/$owner/repos" else "/user/repos"
        val (c2, b2) = post(
            createPath,
            JSONObject().put("name", repo).put("private", !isPublic).put("auto_init", true)
        )
        if (c2 != 201) fail("إنشاء المستودع فشل ($c2): ${msg(b2)}")
        return JSONObject(b2).getString("default_branch")
    }

    /**
     * يرفع كل الملفات في commit واحد عبر Git Data API:
     * بدل ملف واحد = طلبين، هنا عدد الطلبات ثابت تقريبًا (blob لكل ملف + 4 طلبات).
     * ولأنه commit واحد، إمّا ينجح الرفع كله أو يفشل كله.
     */
    fun commitFiles(repo: String, files: List<Pair<String, ByteArray>>, branch: String, message: String) {
        val (rc, rb) = get("/repos/$owner/$repo/git/ref/heads/$branch")
        if (rc != 200) fail("قراءة الفرع فشلت ($rc): ${msg(rb)}")
        val headSha = JSONObject(rb).getJSONObject("object").getString("sha")

        val (cc, cb) = get("/repos/$owner/$repo/git/commits/$headSha")
        if (cc != 200) fail("قراءة الـ commit فشلت ($cc): ${msg(cb)}")
        val baseTree = JSONObject(cb).getJSONObject("tree").getString("sha")

        val entries = JSONArray()
        for ((path, bytes) in files) {
            val (bc, bb) = post(
                "/repos/$owner/$repo/git/blobs",
                JSONObject()
                    .put("content", Base64.encodeToString(bytes, Base64.NO_WRAP))
                    .put("encoding", "base64")
            )
            if (bc != 201) fail("رفع $path فشل ($bc): ${msg(bb)}")
            // gradlew يحتاج صلاحية التنفيذ
            val mode = if (path.substringAfterLast('/') == "gradlew") "100755" else "100644"
            entries.put(
                JSONObject().put("path", path).put("mode", mode).put("type", "blob")
                    .put("sha", JSONObject(bb).getString("sha"))
            )
        }

        val (tc, tb) = post(
            "/repos/$owner/$repo/git/trees",
            JSONObject().put("base_tree", baseTree).put("tree", entries)
        )
        if (tc != 201) fail("إنشاء الشجرة فشل ($tc): ${msg(tb)}")
        val treeSha = JSONObject(tb).getString("sha")

        val (kc, kb) = post(
            "/repos/$owner/$repo/git/commits",
            JSONObject().put("message", message).put("tree", treeSha)
                .put("parents", JSONArray().put(headSha))
        )
        if (kc != 201) fail("إنشاء commit فشل ($kc): ${msg(kb)}")
        val newSha = JSONObject(kb).getString("sha")

        val (uc, ub) = patch(
            "/repos/$owner/$repo/git/refs/heads/$branch",
            JSONObject().put("sha", newSha).put("force", false)
        )
        if (uc !in 200..201) fail("تحديث الفرع فشل ($uc): ${msg(ub)}")
    }

    /**
     * يبحث في .github/workflows عن أول ملف .yml أو .yaml ويعيد اسمه فقط
     * (مثل build.yml أو android.yml) بغض النظر عن الاسم.
     */
    fun findWorkflowFile(repo: String, branch: String): String {
        val (code, body) = get("/repos/$owner/$repo/contents/.github/workflows?ref=$branch")
        if (code != 200) fail("لا يوجد مجلد .github/workflows أو فشل الوصول ($code): ${msg(body)}")
        val arr = JSONArray(body)
        for (i in 0 until arr.length()) {
            val item = arr.getJSONObject(i)
            if (item.optString("type") != "file") continue
            val name = item.optString("name")
            if (name.endsWith(".yml", ignoreCase = true) || name.endsWith(".yaml", ignoreCase = true)) {
                return name
            }
        }
        fail("لم يُعثر على أي ملف workflow (.yml / .yaml) داخل .github/workflows")
    }

    /** يعيد رمز الاستجابة (204 = نجاح). يستخدم اسم الملف الفعلي أيًا كان. */
    fun dispatch(repo: String, branch: String): Int {
        val workflow = findWorkflowFile(repo, branch)
        return post(
            "/repos/$owner/$repo/actions/workflows/$workflow/dispatches",
            JSONObject().put("ref", branch)
        ).first
    }

    fun latestRunId(repo: String): Long {
        val (c, b) = get("/repos/$owner/$repo/actions/runs?event=workflow_dispatch&per_page=1")
        if (c != 200) return 0
        val runs = JSONObject(b).getJSONArray("workflow_runs")
        return if (runs.length() > 0) runs.getJSONObject(0).getLong("id") else 0
    }

    fun run(repo: String, runId: Long): JSONObject {
        val (c, b) = get("/repos/$owner/$repo/actions/runs/$runId")
        if (c != 200) fail("قراءة حالة البناء فشلت ($c)")
        return JSONObject(b)
    }

    fun firstArtifactId(repo: String, runId: Long): Long? {
        val (c, b) = get("/repos/$owner/$repo/actions/runs/$runId/artifacts")
        if (c != 200) return null
        val list = JSONObject(b).getJSONArray("artifacts")
        return if (list.length() > 0) list.getJSONObject(0).getLong("id") else null
    }

    fun downloadArtifact(repo: String, artifactId: Long, dest: File) {
        val req = builder("$api/repos/$owner/$repo/actions/artifacts/$artifactId/zip").build()
        http.newCall(req).execute().use { r ->
            if (!r.isSuccessful) fail("تحميل الملف فشل (${r.code})")
            dest.outputStream().use { out -> r.body!!.byteStream().copyTo(out) }
        }
    }
}
