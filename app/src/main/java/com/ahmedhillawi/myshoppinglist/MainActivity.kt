package com.ahmedhillawi.myshoppinglist

import android.content.Intent
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.lifecycle.compose.LifecycleStartEffect
import com.ahmedhillawi.myshoppinglist.ui.HouseholdOnboardingScreen
import com.ahmedhillawi.myshoppinglist.ui.LoginScreen
import com.ahmedhillawi.myshoppinglist.ui.theme.MyShoppingListTheme
import com.ahmedhillawi.myshoppinglist.viewmodel.HouseholdViewModel
import com.ahmedhillawi.myshoppinglist.viewmodel.ShoppingListViewModel
import io.github.jan.supabase.auth.auth
import io.github.jan.supabase.auth.handleDeeplinks
import io.github.jan.supabase.auth.status.SessionStatus

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        val splashScreen = installSplashScreen()

        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        handleAuthDeeplink(intent)

        splashScreen.setKeepOnScreenCondition {
            val currentStatus = supabase.auth.sessionStatus.value
            currentStatus is SessionStatus.Initializing
        }

        setContent {
            val sessionStatus by supabase.auth.sessionStatus.collectAsState()
            val recoveryInProgress by isPasswordRecoveryInProgress

            MyShoppingListTheme() {
                Surface(color = MaterialTheme.colorScheme.background) {
                    when {
                        // Supabase goes back to Initializing whenever the app is in the
                        // background, and reports RefreshFailure while it keeps retrying an
                        // expired session without network. The user is still signed in in both
                        // cases (a revoked session becomes NotAuthenticated), so don't show login.
                        !recoveryInProgress && (sessionStatus is SessionStatus.Initializing ||
                            sessionStatus is SessionStatus.RefreshFailure) -> LoadingScreen()
                        // Combined into one condition (rather than a separate recoveryInProgress
                        // branch above this one) deliberately: LoginScreen() must stay the exact
                        // same call site while `recoveryInProgress` flips from false to true mid
                        // flow, or Compose treats the switch between `when` branches as leaving
                        // one group and entering another, disposing LoginScreen's remembered
                        // state (the pending OTP email, everything) and remounting it from
                        // scratch right as the OTP screen should appear.
                        recoveryInProgress || sessionStatus !is SessionStatus.Authenticated -> LoginScreen()
                        else -> {
                            val householdViewModel: HouseholdViewModel by viewModels()
                            val household by householdViewModel.household.collectAsState()
                            val isLoadingHousehold by householdViewModel.isLoading.collectAsState()
                            val resolvedUserId by householdViewModel.resolvedUserId.collectAsState()
                            val viewModel: ShoppingListViewModel by viewModels()

                            // Both ViewModels are retrieved via `by viewModels()` and survive a
                            // sign-out/sign-in within the same Activity, so re-resolve/reset their
                            // state whenever the authenticated user changes — otherwise a second
                            // account signing in on the same device would see the previous
                            // account's household and items. Tied to visibility so that a
                            // household lookup failing without network is retried only while
                            // the app is on screen and the user is signed in.
                            val userId = (sessionStatus as SessionStatus.Authenticated).session.user?.id
                            LifecycleStartEffect(userId) {
                                viewModel.reset(userId)
                                userId?.let { householdViewModel.resolveHousehold(it) }
                                onStopOrDispose { householdViewModel.stopResolving() }
                            }

                            when {
                                // resolvedUserId != userId (not just isLoadingHousehold) catches
                                // the frame where a new user just signed in but resolveHousehold()
                                // hasn't run yet: LifecycleStartEffect(userId) above is a post-composition
                                // side effect, so this very composition still sees `household` and
                                // `isLoadingHousehold` exactly as the previous user left them.
                                // Without this check that stale household briefly renders under
                                // the new user's identity, ShoppingListViewModel.start() fires for
                                // it once, and its own idempotency guard then permanently ignores
                                // the correct start() call once the new user legitimately joins
                                // that same household later.
                                isLoadingHousehold || resolvedUserId != userId -> LoadingScreen()
                                household == null -> {
                                    HouseholdOnboardingScreen(householdViewModel)
                                }
                                else -> {
                                    val currentHousehold = household!!
                                    // Reloads on every return from the background. Supabase's
                                    // own session status can't be relied on for that: after a
                                    // cold start it ignores the app lifecycle until the first
                                    // token refresh.
                                    LifecycleStartEffect(currentHousehold.id) {
                                        viewModel.start(currentHousehold.id!!)
                                        onStopOrDispose { viewModel.stop() }
                                    }
                                    ShoppingListScreen(viewModel, currentHousehold, householdViewModel)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    // singleTask (see AndroidManifest.xml) routes a deep link to the already-running instance
    // here instead of creating a new one.
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleAuthDeeplink(intent)
    }

    // Supabase's email confirmation link redirects to myshoppinglist://login-callback with the
    // session tokens attached — the confirmation itself already happened server-side by this
    // point, this just picks up the resulting session so the user lands signed in instead of
    // having to sign in manually. No-ops for any intent that isn't this redirect (e.g. the normal
    // launcher intent), so it's safe to call unconditionally.
    private fun handleAuthDeeplink(intent: Intent) {
        supabase.handleDeeplinks(
            intent,
            onSessionSuccess = { Log.i("MainActivity", "Session established from auth deeplink") },
            onError = { e -> Log.w("MainActivity", "Failed to handle auth deeplink", e) }
        )
    }
}

@Composable
private fun LoadingScreen() {
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        CircularProgressIndicator()
    }
}
