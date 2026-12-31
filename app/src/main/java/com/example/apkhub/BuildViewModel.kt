package com.example.apkhub

import android.app.Application
import androidx.lifecycle.AndroidViewModel

/** الواجهة فقط: تشغّل BuildService وتعرض حالتها. البناء نفسه يعمل في الخدمة. */
class BuildViewModel(app: Application) : AndroidViewModel(app) {

    val logs = BuildRunner.logs
    val running = BuildRunner.running

    fun build(project: String, toOrg: Boolean, isPublic: Boolean) {
        if (running.value) return
        BuildService.start(getApplication(), project, toOrg, isPublic)
    }
}
