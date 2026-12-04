package com.shahaabapps.filestorm.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.shahaabapps.filestorm.ui.components.pressScale
import com.shahaabapps.filestorm.ui.theme.fsColors

@Composable
fun LockScreen(onRequestUnlock: () -> Unit) {
    // Fire the biometric prompt as soon as the lock screen appears.
    LaunchedEffect(Unit) { onRequestUnlock() }

    Column(
        modifier = Modifier
            .fillMaxSize()
            // The fill and the touch blocker cover the whole window, including
            // under the system bars; only the content is inset. Insetting first
            // would leave transparent strips top and bottom showing the app —
            // and, worse, taps in those strips would reach it while locked.
            .background(fsColors.groupedBackground)
            // Consume all touches so the app underneath can't be poked while locked.
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
            ) {}
            .systemBarsPadding()
            // Centred while there is room, scrollable when there is not, so a
            // short window cannot cut off the Unlock button and strand the user
            // in a locked app. See PermissionScreen, which has the same shape.
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 32.dp, vertical = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(0.dp, Alignment.CenterVertically),
    ) {
        Box(
            Modifier
                .size(96.dp)
                .clip(CircleShape)
                .background(
                    Brush.linearGradient(listOf(fsColors.accent, fsColors.accent.copy(alpha = 0.7f)))
                ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Rounded.Lock, null, tint = Color.White, modifier = Modifier.size(44.dp))
        }
        Spacer(Modifier.height(28.dp))
        Text(
            "File Storm is Locked",
            style = MaterialTheme.typography.headlineMedium,
            color = fsColors.label,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(10.dp))
        Text(
            "Unlock with your fingerprint, face or device PIN to continue.",
            style = MaterialTheme.typography.bodyMedium,
            color = fsColors.secondaryLabel,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(36.dp))
        Box(
            Modifier
                .clip(RoundedCornerShape(14.dp))
                .background(fsColors.accent)
                .pressScale(onRequestUnlock)
                .padding(horizontal = 40.dp, vertical = 14.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text("Unlock", style = MaterialTheme.typography.titleMedium, color = Color.White)
        }
    }
}
