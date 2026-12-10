package com.cvfollow.android

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.cvfollow.android.ui.AudioFollowScreen
import com.cvfollow.android.ui.CameraReportScreen
import com.cvfollow.android.ui.CameraSetupScreen
import com.cvfollow.android.ui.DemoScreen
import com.cvfollow.android.ui.FollowModeScreen
import com.cvfollow.android.ui.HomeScreen
import com.cvfollow.android.ui.PersonFollowScreen
import com.cvfollow.android.ui.PoseDetectionScreen
import com.cvfollow.android.ui.RobotControlScreen
import com.cvfollow.android.ui.CvFollowTheme
import com.cvfollow.android.ui.TagDetectionScreen

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            CvFollowTheme {
                Surface(Modifier.fillMaxSize()) { App() }
            }
        }
    }
}

/** Every screen in the app. [ready] = false shows it on the home menu as "coming soon". */
enum class Screen(val title: String, val description: String, val ready: Boolean) {
    Home("CV Follow Android", "", true),
    CameraSetup("Camera Setup", "Choose the camera and lens; set zoom, focus and exposure", true),
    CameraReport("Camera Report", "List every camera the phone exposes, to share for troubleshooting", true),
    TagDetection("Tag Detection", "Live AprilTag detection with distance and angle", true),
    RobotControl("Robot Control", "Connect over USB serial and drive manually", true),
    FollowMode("Follow Mode", "Follow a tag at a set distance", true),
    PoseDetection("Pose Detection (test)", "YOLO pose model on the NPU: people and skeletons over the camera", true),
    PersonFollow("Person Follow Mode", "Follow a selected person at a set distance (no tag needed)", true),
    AudioFollow("Audio Follow", "Turn to face the audio beacon (direction from the mic array)", true),
    Demo("Demo: Camera + Microphone", "Find a person by sound, follow them by camera, and search by sound if they are lost", true),
}

@Composable
private fun App() {
    var screen by rememberSaveable { mutableStateOf(Screen.Home) }
    val goHome = { screen = Screen.Home }
    BackHandler(enabled = screen != Screen.Home, onBack = goHome)

    when (screen) {
        Screen.CameraSetup -> CameraSetupScreen(onBack = goHome)
        Screen.CameraReport -> CameraReportScreen(onBack = goHome)
        Screen.TagDetection -> TagDetectionScreen(onBack = goHome)
        Screen.RobotControl -> RobotControlScreen(onBack = goHome)
        Screen.FollowMode -> FollowModeScreen(onBack = goHome)
        Screen.PoseDetection -> PoseDetectionScreen(onBack = goHome)
        Screen.PersonFollow -> PersonFollowScreen(onBack = goHome)
        Screen.AudioFollow -> AudioFollowScreen(onBack = goHome)
        Screen.Demo -> DemoScreen(onBack = goHome)
        // Screens that aren't built yet can't be opened from the menu.
        else -> HomeScreen(onOpen = { screen = it })
    }
}
