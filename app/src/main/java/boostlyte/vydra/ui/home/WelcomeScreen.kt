package boostlyte.vydra.ui.home

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import boostlyte.vydra.R
import boostlyte.vydra.ui.AppViewModel
import boostlyte.vydra.ui.Fc
import boostlyte.vydra.ui.FcType
import boostlyte.vydra.ui.GlyphIcon
import boostlyte.vydra.ui.LucideIcons
import boostlyte.vydra.ui.glyph

/** First-visit welcome screen with hero artwork, sign-in / sign-up, and "Not now". */
@Composable
fun WelcomeScreen(vm: AppViewModel) {
    val account = vm.accountState
    BackHandler { vm.dismissWelcome() }

    Box(
        Modifier
            .fillMaxSize()
            .background(Fc.Black)
            .drawBehind {
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(Fc.Accent.copy(alpha = 0.22f), Color.Transparent),
                        center = Offset(size.width * 0.5f, size.height * 0.16f),
                        radius = size.maxDimension * 0.65f,
                    ),
                    radius = size.maxDimension * 0.65f,
                    center = Offset(size.width * 0.5f, size.height * 0.16f),
                )
            }
            .testTag("screen_welcome"),
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding()
                .verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(
                Modifier
                    .widthIn(max = 540.dp)
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 12.dp),
            ) {
                // Header row with brand mark + quick "Not now" skip button
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Image(
                        painter = painterResource(R.drawable.ic_launcher_tile),
                        contentDescription = "Vydra",
                        modifier = Modifier
                            .size(34.dp)
                            .clip(RoundedCornerShape(9.dp)),
                    )
                    Spacer(Modifier.width(10.dp))
                    Text("Vydra", style = FcType.Header, color = Fc.Title)
                    Spacer(Modifier.width(8.dp))
                    Box(
                        Modifier
                            .clip(CircleShape)
                            .background(Fc.Accent.copy(alpha = 0.16f))
                            .border(1.dp, Fc.Hairline, CircleShape)
                            .padding(horizontal = 9.dp, vertical = 3.dp),
                    ) {
                        Text("Creator Studio", style = FcType.Badge, color = Fc.AccentLight)
                    }
                    Spacer(Modifier.weight(1f))
                    Row(
                        Modifier
                            .heightIn(min = 48.dp)
                            .clip(CircleShape)
                            .clickable(enabled = !account.busy, role = Role.Button) { vm.dismissWelcome() }
                            .padding(horizontal = 14.dp)
                            .testTag("welcome_not_now_button")
                            .semantics { contentDescription = "Not now, skip sign in" },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "Not now",
                            style = FcType.Label.copy(fontSize = 14.sp, fontWeight = FontWeight.Medium),
                            color = Fc.Secondary,
                        )
                    }
                }

                Spacer(Modifier.height(12.dp))

                // Hero artwork card with atmospheric bottom gradient and headline
                Box(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(24.dp))
                        .background(Fc.Layer1)
                        .border(1.dp, Fc.Hairline, RoundedCornerShape(24.dp)),
                ) {
                    Image(
                        painter = painterResource(R.drawable.img_welcome_hero),
                        contentDescription = "Vydra video studio hero illustration",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .fillMaxWidth()
                            .aspectRatio(16f / 9f)
                            .testTag("welcome_hero_image"),
                    )
                    Box(
                        Modifier
                            .matchParentSize()
                            .background(
                                Brush.verticalGradient(
                                    0.0f to Color.Transparent,
                                    0.42f to Fc.Black.copy(alpha = 0.25f),
                                    1.0f to Fc.Layer1.copy(alpha = 0.96f),
                                ),
                            ),
                    )
                    Column(
                        Modifier
                            .align(Alignment.BottomStart)
                            .fillMaxWidth()
                            .padding(18.dp),
                    ) {
                        Text(
                            "Edit, voice & pace — 100% free",
                            style = FcType.PanelTitle.copy(fontSize = 22.sp),
                            color = Fc.Title,
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "Everything runs offline on your phone. Only online caption generation requires an account.",
                            style = FcType.BodySmall,
                            color = Fc.Body,
                        )
                    }
                }

                Spacer(Modifier.height(12.dp))

                // Feature highlights row
                Row(
                    Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    WelcomeFeaturePill(LucideIcons.Speech, "Offline AI Voices")
                    WelcomeFeaturePill(LucideIcons.Zap, "Auto Duck & Pacing")
                    WelcomeFeaturePill(LucideIcons.Captions, "Online Captions")
                }

                Spacer(Modifier.height(16.dp))

                // Sign in / Sign up form card
                AuthCard(
                    busy = account.busy,
                    statusMessage = account.statusMessage,
                    isError = account.isError,
                    onModeSwitch = { vm.clearAccountStatus() },
                    onSignIn = { email, password -> vm.signInAccount(email, password) },
                    onSignUp = { email, password, name -> vm.signUpAccount(email, password, name) },
                )

                Spacer(Modifier.height(10.dp))

                // Secondary bottom "Not now" CTA
                Box(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .clip(CircleShape)
                        .border(1.dp, Fc.Divider, CircleShape)
                        .clickable(enabled = !account.busy, role = Role.Button) { vm.dismissWelcome() }
                        .testTag("welcome_skip_bottom_button"),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        "Not now — continue without signing in",
                        style = FcType.Label.copy(fontSize = 14.sp, fontWeight = FontWeight.Medium),
                        color = Fc.Body,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(horizontal = 16.dp),
                    )
                }

                Spacer(Modifier.height(16.dp))
            }
        }
    }
}

@Composable
private fun WelcomeFeaturePill(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
) {
    Row(
        Modifier
            .clip(CircleShape)
            .background(Fc.Layer1)
            .border(1.dp, Fc.Divider, CircleShape)
            .padding(horizontal = 12.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        GlyphIcon(icon.glyph(), Fc.AccentLight, size = 14.dp)
        Text(label, style = FcType.Caption, color = Fc.Body)
    }
}
