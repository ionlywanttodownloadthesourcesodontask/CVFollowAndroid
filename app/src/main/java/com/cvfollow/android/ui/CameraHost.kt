package com.cvfollow.android.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.cvfollow.android.camera.CameraConfig
import com.cvfollow.android.camera.CameraConfigStore
import com.cvfollow.android.camera.CameraEntry
import com.cvfollow.android.camera.CameraInventory
import com.cvfollow.android.camera.CameraSession
import com.cvfollow.android.camera.coercedTo

/** Everything a camera screen needs: the open camera, its settings and the preview view. */
class CameraHost(
    val session: CameraSession,
    val previewView: PreviewView,
    val cameras: List<CameraEntry>,
    /** Inventory entry for the camera that is open (or about to be). */
    val camera: CameraEntry?,
    /** Camera2 id of the camera that is actually open. */
    val openCameraId: String?,
    /** The saved settings, made valid for [camera]. */
    val config: CameraConfig,
    /** Changes and saves the camera settings. */
    val update: (CameraConfig) -> Unit,
)

/**
 * Opens the camera with the saved [CameraConfig] and keeps it matching the config. The camera
 * closes when the calling screen leaves. Call only once the camera permission is granted.
 */
@Composable
fun rememberCameraHost(): CameraHost {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val view = LocalView.current
    val store = remember { CameraConfigStore(context) }
    val session = remember { CameraSession(context) }
    DisposableEffect(Unit) {
        view.keepScreenOn = true
        onDispose {
            view.keepScreenOn = false
            session.release()
        }
    }

    var config by remember { mutableStateOf(store.load()) }
    var cameras by remember { mutableStateOf<List<CameraEntry>>(emptyList()) }
    LaunchedEffect(Unit) { cameras = CameraInventory.load(context, session.provider()) }

    val openId by session.openCameraId.collectAsStateWithLifecycle()
    val camera = cameras.firstOrNull { it.id == (config.cameraId ?: openId) }
    val effective = config.coercedTo(camera)
    val previewView = remember {
        PreviewView(context).apply { scaleType = PreviewView.ScaleType.FIT_CENTER }
    }
    LaunchedEffect(effective) { session.apply(owner, previewView, effective) }

    return CameraHost(session, previewView, cameras, camera, openId, effective) {
        config = it
        store.save(it)
    }
}

/** Screen frame with a back button and title; asks for camera permission before [content]. */
@Composable
fun CameraScreenFrame(title: String, onBack: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    val context = LocalContext.current
    var granted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED,
        )
    }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        granted = it
    }
    LaunchedEffect(Unit) { if (!granted) launcher.launch(Manifest.permission.CAMERA) }

    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("‹ Back") }
            Text(title, style = MaterialTheme.typography.titleLarge)
        }
        if (granted) {
            content()
        } else {
            Column(Modifier.padding(16.dp)) {
                Text("The camera permission is needed to show the camera.")
                Button(onClick = { launcher.launch(Manifest.permission.CAMERA) }) {
                    Text("Grant permission")
                }
            }
        }
    }
}
