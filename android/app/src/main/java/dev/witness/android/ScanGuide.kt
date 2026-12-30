package dev.witness.android

import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

@Composable
fun ScanIntro(tracking: TakeTracking, start: () -> Unit) {
    val links = LocalUriHandler.current
    Column(Modifier.fillMaxSize().background(Base).verticalScroll(rememberScrollState()).padding(22.dp),
        verticalArrangement = Arrangement.Center) {
        Text(if (tracking == TakeTracking.OFF) "Scan setup" else tracking.title,
            fontSize = 25.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(12.dp))
        val steps = when (tracking) {
            TakeTracking.FACE -> listOf(
                "Use the front camera. Keep one face in view in even light.",
                "When Face tracked appears, tap record. Video continues if you move out of view.",
                "The recording and ZIP include a 3D mesh of your face. Room depth is unavailable."
            )
            TakeTracking.DEPTH -> listOf(
                "Use the rear camera to record video, camera movement and scene depth together.",
                "Aim at a bright, detailed surface and move slowly sideways until Depth ready appears.",
                "Tap record. Watch the depth map count. Video continues if tracking drops."
            )
            TakeTracking.OFF -> listOf(
                "Aim at a well-lit object with clear edges. Avoid blank walls and mirrors.",
                "Move the phone slowly from side to side. Keep the object in view.",
                "When tracking is ready, tap record and walk slowly around the scene."
            )
        }
        steps.forEachIndexed { i, text ->
            Row(Modifier.padding(vertical = 8.dp)) {
                Text("0${i + 1}", fontFamily = Mono, color = Muted, fontSize = 13.sp, modifier = Modifier.width(36.dp))
                Text(text, fontSize = 15.sp, lineHeight = 21.sp)
            }
        }
        Spacer(Modifier.height(12.dp))
        HorizontalDivider(color = Line)
        Spacer(Modifier.height(12.dp))
        Text("Google Play Services for AR processes camera and motion data for tracking. Android may ask you to install or update it.",
            color = Muted, fontSize = 12.sp, lineHeight = 17.sp)
        Text("Google Privacy Policy", Modifier.clickable { links.openUri("https://policies.google.com/privacy") }
            .padding(vertical = 11.dp), fontSize = 13.sp, fontWeight = FontWeight.Medium)
        Spacer(Modifier.height(8.dp))
        Button(start, Modifier.fillMaxWidth().height(50.dp)) { Text("Start preview") }
    }
}

/** Sideways travel, with the phone facing the same feature throughout. */
@Composable
private fun SideStep(modifier: Modifier) {
    val loop = rememberInfiniteTransition(label = "Scan guide")
    val travel by loop.animateFloat(-1f, 1f, infiniteRepeatable(
        animation = tween(1750, easing = FastOutSlowInEasing), repeatMode = RepeatMode.Reverse
    ), label = "Side-to-side movement")
    Canvas(modifier) {
        val u = size.height / 80f
        val x = center.x + travel * 39f * u
        val y = center.y
        val thin = 1.5f * u
        for (sign in listOf(-1, 1)) {
            val tip = center.x + sign * 94f * u
            drawLine(Muted, Offset(center.x + sign * 67f * u, y), Offset(tip, y), thin)
            for (dy in listOf(-7, 7)) drawLine(Muted, Offset(tip, y), Offset(tip - sign * 7f * u, y + dy * u), thin)
        }
        for (i in -3..3) drawCircle(Line, 2f * u, Offset(center.x + i * 16f * u, y))
        val start = Offset(x - 16f * u, y - 30f * u)
        val phone = Size(32f * u, 60f * u)
        drawRoundRect(Base, start, phone, CornerRadius(5f * u))
        drawRoundRect(Ink, start, phone, CornerRadius(5f * u), style = Stroke(2f * u))
        drawCircle(Ink, 1.7f * u, Offset(x, y - 24f * u))
        drawLine(Ink, Offset(x - 5f * u, y + 24f * u), Offset(x + 5f * u, y + 24f * u), thin)
        drawCircle(Ink, 6f * u, Offset(x - travel * 3f * u, y), style = Stroke(thin))
    }
}

@Composable
private fun CameraStartup(status: String, face: Boolean) {
    Column(Modifier.fillMaxSize().background(Base).verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        if (face) Icon(Icons.Outlined.Face, null, Modifier.size(56.dp))
        else SideStep(Modifier.fillMaxWidth().height(86.dp))
        Spacer(Modifier.height(18.dp))
        Text(status, fontWeight = FontWeight.SemiBold, fontSize = 20.sp, textAlign = TextAlign.Center,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        Spacer(Modifier.height(12.dp))
        LinearProgressIndicator(Modifier.width(140.dp).height(3.dp), color = Ink, trackColor = Line)
        Spacer(Modifier.height(20.dp))
        Text(if (face) "Look at the front camera and keep your face centered."
            else "Point the rear camera at a bright, detailed surface. Move slowly sideways when the picture appears.",
            color = Muted, fontSize = 15.sp, lineHeight = 21.sp, textAlign = TextAlign.Center)
    }
}

@Composable
fun ScanRecovery(c: CaptureController, restart: (Boolean) -> Unit) {
    Column(Modifier.fillMaxSize().background(Base).verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        Icon(Icons.Outlined.VideocamOff, null, Modifier.size(36.dp), tint = Muted)
        Spacer(Modifier.height(14.dp))
        Text(if (c.trackedTake) "Tracking paused" else "Scan paused", style = MaterialTheme.typography.titleLarge)
        Spacer(Modifier.height(8.dp))
        Text(c.problem.orEmpty(), color = Muted, style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.Center)
        Spacer(Modifier.height(16.dp))
        Button({ restart(c.scanDepth) }) { Text("Try again") }
        if (c.trackedTake) {
            TextButton({ c.selectTracking(TakeTracking.OFF) }) { Text("Use Standard video") }
        } else if (c.scanDepth && c.canRetryWithoutDepth) {
            TextButton({ restart(false) }) { Text("Try camera path only") }
        }
    }
}

@Composable
fun BoxScope.ScanGuide(c: CaptureController, restart: (Boolean) -> Unit) {
    val status = c.scanStatus
    val face = c.trackedTake && c.tracking == TakeTracking.FACE
    if (!c.scanHasImage) {
        CameraStartup(status, face)
        return
    }
    if (c.scanReady) {
        SmallBadge(status, Modifier.align(Alignment.TopCenter).padding(top = 12.dp))
        return
    }
    var slow by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { delay(8500); slow = true }
    val title = when {
        face -> if (c.recording) "Face out of view" else "Looking for a face"
        c.recording -> "Tracking lost"
        else -> "Finding tracking points"
    }
    val guide = when (status) {
        "Face out of view" -> "Center one face in the frame. Light your face from the front."
        "More light needed" -> "Add light or aim at a brighter object with clear edges."
        "Aim at a textured surface" -> "Aim at something with detail, like a bookshelf. Avoid blank walls."
        "Move more slowly" -> "Slow down and keep the same object in view."
        "Camera unavailable" -> "Close other camera apps, then retry."
        else -> "Move slowly side to side. Keep the camera pointed at the same object."
    }
    Column(Modifier.align(Alignment.BottomCenter).padding(14.dp).fillMaxWidth()
        .background(Color.Black.copy(.82f), RoundedCornerShape(14.dp))
        .padding(horizontal = 16.dp, vertical = 14.dp)
        .semantics { liveRegion = LiveRegionMode.Polite }) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(if (face) Icons.Outlined.Face else Icons.Outlined.SwapHoriz, null, Modifier.size(23.dp), tint = if (c.recording) Warn else Ink)
            Spacer(Modifier.width(8.dp))
            Text(title, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
        }
        Spacer(Modifier.height(5.dp))
        Text(guide, fontSize = 14.sp, lineHeight = 20.sp, color = Ink)
        if (slow && !c.busy) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton({ restart(c.scanDepth) }) { Text("Retry") }
                if (c.scanDepth && c.canRetryWithoutDepth)
                    TextButton({ restart(false) }) { Text("Camera path only") }
            }
        }
    }
}
