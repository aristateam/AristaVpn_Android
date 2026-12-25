package com.aristavpn.app.ui.tv.about

import androidx.activity.viewModels
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.aristavpn.app.R
import com.aristavpn.app.ui.mobile.base.BaseComponentActivity
import com.aristavpn.app.vm.AboutViewModel

class TvAboutActivity : BaseComponentActivity() {
    private val viewModel: AboutViewModel by viewModels()

    @Composable
    override fun ScreenContent() {
        val context = LocalContext.current
        Scaffold(topBar = {
            Row(Modifier.padding(horizontal = 48.dp, vertical = 16.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Button(onClick = { finish() }) { Text(stringResource(R.string.action_back)) }
                Text(stringResource(R.string.title_about), style = MaterialTheme.typography.titleLarge)
            }
        }) { padding ->
            Column(Modifier.fillMaxSize().padding(padding).padding(horizontal = 48.dp, vertical = 8.dp)) {
                Text("AristaVpn", style = MaterialTheme.typography.headlineSmall)
                Text("An Android VPN client for AristaPanel subscriptions, powered by Xray.", modifier = Modifier.padding(top = 12.dp))
                Text("Developer: Arista Team", modifier = Modifier.padding(top = 8.dp))
                Text("GitHub: https://github.com/aristateam/AristaVpn_Android", color = MaterialTheme.colorScheme.primary, modifier = Modifier.clickable { viewModel.openGithubUrl(context) }.padding(top = 8.dp))
                Text("Open-source software licensed under GNU General Public License v3.0.", modifier = Modifier.padding(top = 8.dp, bottom = 16.dp))
                Button(onClick = { viewModel.openTelegramChannelUrl(context) }) {
                    Text(stringResource(R.string.title_tg_channel))
                }
            }
        }
    }
}
