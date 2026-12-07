package com.mirainime

import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import android.content.Context

@CloudstreamPlugin
class MirainimePlugin: Plugin() {
    override fun load(context: Context) {
        registerMainAPI(MirainimeProvider())
    }
}
