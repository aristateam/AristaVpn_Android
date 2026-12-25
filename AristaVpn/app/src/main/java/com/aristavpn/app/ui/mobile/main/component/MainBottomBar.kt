package com.aristavpn.app.ui.mobile.main.component

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aristavpn.app.R
import com.aristavpn.app.ui.mobile.compose.colorFabInactiveDark
import com.aristavpn.app.ui.mobile.compose.colorFabInactiveLight
import com.aristavpn.app.ui.mobile.main.MainAction
import kotlinx.coroutines.launch

private val START_BUTTON_SIZE = 160.dp
private val START_ICON_SIZE = 96.dp
private val BAR_MAX_WIDTH = 480.dp

/** The connection control is deliberately independent from the bottom status track. */
@Composable
fun StartActionButton(
    isRunning: Boolean,
    isTesting: Boolean,
    isConnected: Boolean,
    isDarkTheme: Boolean,
    onAction: (MainAction) -> Unit,
    modifier: Modifier = Modifier,
) {
    val rotation = remember { Animatable(0f) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(isRunning) {
        if (!isRunning) rotation.snapTo(0f)
    }

    val pulseTransition = rememberInfiniteTransition(label = "startButtonPulse")
    val pulseFraction by pulseTransition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 650),
            repeatMode = RepeatMode.Reverse
        ),
        label = "startButtonPulseFraction"
    )
    val shouldPulseOrange = isTesting || (isRunning && !isConnected)
    val pulseColor = if (shouldPulseOrange) {
        lerp(Color(0xFFF97910), Color(0xFFFFB347), pulseFraction)
    } else {
        lerp(Color(0xFF16A34A), Color(0xFF86EFAC), pulseFraction)
    }
    val buttonColor = when {
        shouldPulseOrange -> pulseColor
        isRunning -> Color(0xFF16A34A)
        isDarkTheme -> colorFabInactiveDark
        else -> colorFabInactiveLight
    }

    FloatingActionButton(
        onClick = {
            if (!isRunning) {
                scope.launch {
                    rotation.animateTo(720f, animationSpec = tween(durationMillis = 3000))
                }
            }
            onAction(MainAction.ToggleService)
        },
        modifier = modifier.size(START_BUTTON_SIZE),
        shape = CircleShape,
        containerColor = buttonColor,
        contentColor = Color.White,
    ) {
        Icon(
            painter = painterResource(R.mipmap.ic_launcher),
            contentDescription = stringResource(
                if (isRunning) R.string.acc_stop else R.string.acc_start
            ),
            tint = Color.Unspecified,
            modifier = Modifier
                .size(START_ICON_SIZE)
                .graphicsLayer { rotationZ = rotation.value },
        )
    }
}

/** Fixed bottom connection/status track; tapping it still tests the current server. */
@Composable
fun MainBottomBar(
    displayText: String,
    isRunning: Boolean,
    isDarkTheme: Boolean,
    onAction: (MainAction) -> Unit,
    modifier: Modifier = Modifier,
) {
    val textSize = 14.sp
    val trackHeight = maxOf(54.dp, with(LocalDensity.current) { (textSize * 2.6f).toDp() })

    Box(
        modifier = modifier
            .widthIn(max = BAR_MAX_WIDTH)
            .fillMaxWidth()
            .windowInsetsPadding(WindowInsets.navigationBars)
            .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 14.dp)
            .height(trackHeight)
            .shadow(3.dp, CircleShape)
            .clip(CircleShape)
            .background(Color(0xFF1E3A8A))
            .clickable { onAction(MainAction.TestCurrentServer) }
            .padding(horizontal = 20.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        var fontSize by remember(displayText) { mutableFloatStateOf(14f) }
        Text(
            text = displayText,
            style = MaterialTheme.typography.bodyMedium.copy(
                fontSize = fontSize.sp,
                lineHeight = (fontSize * 1.3f).sp,
                lineHeightStyle = LineHeightStyle(
                    alignment = LineHeightStyle.Alignment.Center,
                    trim = LineHeightStyle.Trim.None,
                ),
            ),
            textAlign = TextAlign.Start,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            onTextLayout = { layout ->
                if (layout.hasVisualOverflow && fontSize > 10f) fontSize -= 1f
            },
            modifier = Modifier.semantics { contentDescription = displayText },
        )
    }
}
