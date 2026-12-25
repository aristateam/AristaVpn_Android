package com.aristavpn.app.ui.mobile

import androidx.activity.viewModels
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalContext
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
            Column(Modifier.fillMaxSize().padding(innerPadding).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp)) {
                Text("AristaVpn", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.padding(top = 24.dp))
                Text("An Android VPN client for AristaPanel subscriptions, powered by Xray.", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 8.dp, bottom = 16.dp))
                Text("Developer: Arista Team", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(bottom = 8.dp))
                Text("GitHub: https://github.com/aristateam/AristaVpn_Android", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary, modifier = Modifier.clickable { viewModel.openGithubUrl(context) }.padding(bottom = 8.dp))
                Text("Open-source software licensed under GNU General Public License v3.0.", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(bottom = 16.dp))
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
