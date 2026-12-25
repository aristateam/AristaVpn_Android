package com.aristavpn.app.vm

import android.app.Application
import android.content.Context
import com.aristavpn.app.AppConfig
import com.aristavpn.app.util.Utils

class AboutViewModel(application: Application) : BaseViewModel(application) {
    fun openGithubUrl(context: Context) {
        Utils.openUri(context, "https://github.com/aristateam/AristaVpn_Android")
    }

    fun openTelegramChannelUrl(context: Context) {
        Utils.openUri(context, AppConfig.TG_CHANNEL_URL)
    }
}
