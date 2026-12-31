package com.example.apkhub

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.util.zip.ZipInputStream

/** حالة البناء مشتركة بين الخدمة والواجهة، فتبقى حتى لو أُغلقت الشاشة. */
object BuildRunner {
    val logs = MutableStateFlow<List<String>>(emptyList())
    val running = MutableStateFlow(false)
    fun log(line: String) { logs.update { it + line } }
}

/**
 * خدمة أمامية (Foreground Service): تبقي الرفع والبناء يعملان
 * حتى لو خرج المستخدم من التطبيق أو أطفأ الشاشة.
 */
class BuildService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // يجب استدعاء startForeground خلال 5 ثوانٍ من بدء الخدمة
        goForeground()
        val project = intent?.getStringExtra(EXTRA_PROJECT)
        if (intent == null || project == null || !BuildRunner.running.compareAndSet(false, true)) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val toOrg = intent.getBooleanExtra(EXTRA_TO_ORG, false)
        val isPublic = intent.getBooleanExtra(EXTRA_IS_PUBLIC, true)
        BuildRunner.logs.value = emptyList()

        scope.launch {
            try {
                runBuildPipeline(applicationContext, project, toOrg, isPublic)
            } catch (e: Exception) {
                BuildRunner.log("خطأ: ${e.message}")
            } finally {
                BuildRunner.running.value = false
                @Suppress("DEPRECATION")
                stopForeground(true)
                stopSelf(startId)
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        super.onDestroy()
    }

    private fun goForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "بناء التطبيقات", NotificationManager.IMPORTANCE_LOW)
        )
        val notif: Notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("جارٍ بناء التطبيق")
            .setContentText("يعمل في الخلفية حتى يكتمل الرفع والبناء")
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    companion object {
        private const val CHANNEL_ID = "build"
        private const val NOTIF_ID = 1001
        private const val EXTRA_PROJECT = "project"
        private const val EXTRA_TO_ORG = "toOrg"
        private const val EXTRA_IS_PUBLIC = "isPublic"

        fun start(ctx: Context, project: String, toOrg: Boolean, isPublic: Boolean) {
            val i = Intent(ctx, BuildService::class.java)
                .putExtra(EXTRA_PROJECT, project)
                .putExtra(EXTRA_TO_ORG, toOrg)
                .putExtra(EXTRA_IS_PUBLIC, isPublic)
            ctx.startForegroundService(i)
        }
    }
}

private suspend fun runBuildPipeline(ctx: Context, project: String, toOrg: Boolean, isPublic: Boolean) {
    fun log(s: String) = BuildRunner.log(s)
    val dao = AppDatabase.get(ctx).appDao()

    val cfg = GitHubSettings.load(ctx)
        ?: error("اضبط حساب GitHub أولًا (تبويب المشاريع ← GitHub)")
    val target = if (toOrg) {
        cfg.org.ifBlank { error("أدخل اسم المنظمة في إعدادات GitHub أولًا") }
    } else cfg.owner
    val gh = GitHubClient(cfg.token, target)

    log("التحقق من المستودع $target/$project…")
    val branch = gh.ensureRepo(project, isPublic, toOrg)

    val paths = ProjectStore.files(ctx, project)
    log("رفع ${paths.size} ملف في commit واحد…")
    gh.commitFiles(
        project,
        paths.map { it to ProjectStore.readBytes(ctx, project, it) },
        branch,
        "Upload from ApkHub"
    )
    log("✓ تم الرفع")

    val before = gh.latestRunId(project)
    log("تشغيل البناء…")
    var code = 0
    repeat(6) {
        if (code != 204) {
            code = gh.dispatch(project, branch)
            if (code != 204) delay(3000) // قد يتأخر تسجيل الـ workflow لثوانٍ
        }
    }
    if (code != 204) error("تعذّر تشغيل الـ workflow (رمز $code). تأكد أن التوكن يملك صلاحية workflow")

    var runId = 0L
    repeat(20) {
        if (runId == 0L) {
            delay(3000)
            val id = gh.latestRunId(project)
            if (id > before) runId = id
        }
    }
    if (runId == 0L) error("لم يبدأ البناء")

    log("جارٍ البناء على GitHub…")
    val deadline = System.currentTimeMillis() + 20 * 60_000
    var run = gh.run(project, runId)
    while (run.getString("status") != "completed") {
        if (System.currentTimeMillis() > deadline) error("انتهت مهلة البناء")
        delay(8000)
        run = gh.run(project, runId)
    }
    val runUrl = run.optString("html_url")
    if (run.optString("conclusion") != "success") {
        error("فشل البناء. راجع السجل: $runUrl")
    }

    log("تحميل الـ APK…")
    val artifactId = gh.firstArtifactId(project, runId) ?: error("لا يوجد ملف ناتج")
    val zip = File(ctx.cacheDir, "artifact_$runId.zip")
    gh.downloadArtifact(project, artifactId, zip)

    val apk = File(ApkTools.apksDir(ctx), "build_${project}_${System.currentTimeMillis()}.apk")
    var found = false
    ZipInputStream(zip.inputStream()).use { zin ->
        var entry = zin.nextEntry
        while (entry != null) {
            if (entry.name.endsWith(".apk")) {
                apk.outputStream().use { zin.copyTo(it) }
                found = true
                break
            }
            entry = zin.nextEntry
        }
    }
    zip.delete()
    if (!found) error("لم أجد APK داخل الملف الناتج")

    val info = ApkTools.readInfo(ctx, apk)
    if (info == null) {
        apk.delete()
        error("الـ APK الناتج غير صالح")
    }
    dao.insert(
        AppEntry(
            name = info.name,
            packageName = info.packageName,
            versionName = info.versionName,
            versionCode = info.versionCode,
            filePath = apk.absolutePath,
            sourceUrl = runUrl
        )
    )
    log("✓ تمت إضافة ${info.name} إلى تبويب التطبيقات")
}
