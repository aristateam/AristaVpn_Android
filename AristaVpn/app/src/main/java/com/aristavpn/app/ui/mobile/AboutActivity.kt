package com.aristavpn.app.ui.mobile

import androidx.activity.viewModels
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import com.aristavpn.app.R
import com.aristavpn.app.ui.mobile.base.BaseComponentActivity
import com.aristavpn.app.ui.mobile.compose.AppTopBar
import com.aristavpn.app.ui.mobile.compose.NavigationBarsSpacer
import com.aristavpn.app.ui.mobile.compose.SettingsMenuItem
import com.aristavpn.app.vm.AboutViewModel

class AboutActivity : BaseComponentActivity() {
    private val viewModel: AboutViewModel by viewModels()

    @Composable
    override fun ScreenContent() {
        val context = LocalContext.current
        Scaffold(
            contentWindowInsets = WindowInsets(0),
            topBar = { AppTopBar(title = stringResource(R.string.title_about), onBackClick = { finish() }) }
        ) { innerPadding ->
            Column(Modifier.fillMaxSize().padding(innerPadding).verticalScroll(rememberScrollState())) {
                SettingsMenuItem(
                    icon = painterResource(R.drawable.ic_telegram_24dp),
                    title = stringResource(R.string.title_tg_channel),
                    onClick = { viewModel.openTelegramChannelUrl(context) }
                )
                NavigationBarsSpacer()
            }
        }
    }
}
