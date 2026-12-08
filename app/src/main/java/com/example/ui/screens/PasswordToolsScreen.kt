package com.example.ui.screens

import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import kotlinx.coroutines.launch
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.EarthlinkApp
import com.alamiry.earthlinkreseller.R
import com.example.core.model.*
import com.example.domain.repository.SyncStatusState
import com.example.domain.repository.UtowerImportPreview
import com.example.ui.viewmodels.*
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import com.google.android.gms.auth.api.signin.GoogleSignIn
import com.google.android.gms.auth.api.signin.GoogleSignInOptions
import com.google.android.gms.common.api.ApiException

// Formatting helper for Money

@Composable
fun PasswordToolsScreen(
    userIndex: Int,
    userId: String,
    viewModel: EarthlinkSearchViewModel,
    currentLang: String,
    provider: String = com.example.core.model.SasProviders.EARTHLINK,
    onClose: () -> Unit
) {
    val isEarthlink = provider == com.example.core.model.SasProviders.EARTHLINK
    val revealedUser by viewModel.revealedUserPass.collectAsStateWithLifecycle()
    val revealedAcc by viewModel.revealedAccountPass.collectAsStateWithLifecycle()
    val isActionLoading by viewModel.isActionLoading.collectAsStateWithLifecycle()
    val error by viewModel.error.collectAsStateWithLifecycle()
    val success by viewModel.actionSuccess.collectAsStateWithLifecycle()

    var showResetUserPass by rememberSaveable { mutableStateOf(false) }
    var showResetAccPass by rememberSaveable { mutableStateOf(false) }

    var inputUserResetPass by rememberSaveable { mutableStateOf("") }
    var inputAccResetPass by rememberSaveable { mutableStateOf("") }

    // Load passwords automatically when entering
    LaunchedEffect(userIndex, userId, isEarthlink, provider) {
        viewModel.clearErrorAndSuccess()
        viewModel.clearRevealedPasswords()
        if (isEarthlink) {
            viewModel.revealUserPassword(userIndex, userId, explicitProvider = provider)
            viewModel.revealAccountPassword(userIndex, userId, explicitProvider = provider)
        }
    }

    // Auto dismiss and clear inputs on successful action
    LaunchedEffect(success) {
        if (success != null && (success!!.contains("password") || success!!.contains("كلمة مرور") || success!!.contains("الاشتراك") || success!!.contains("البوابة"))) {
            inputUserResetPass = ""
            inputAccResetPass = ""
            kotlinx.coroutines.delay(1200)
            viewModel.clearErrorAndSuccess()
            onClose()
        }
    }

    // Clear password state when leaving the screen
    DisposableEffect(userIndex, userId) {
        onDispose {
            viewModel.clearRevealedPasswords()
            viewModel.clearErrorAndSuccess()
        }
    }

    if (showResetUserPass) {
        ConfirmationDialog(
            title = if (currentLang == "ar") "تأكيد تغيير كلمة مرور البوابة" else "Confirm Portal Password Change",
            message = if (currentLang == "ar") "سيتم إعادة تعيين كلمة مرور البوابة للمشترك $userId. هل ترغب بالاستمرار؟" else "Resetting the portal credentials for $userId. Continue?",
            needsPasswordField = false,
            onCancel = { showResetUserPass = false },
            onConfirm = {
                showResetUserPass = false
                viewModel.changeUserPassword(userIndex, userId, inputUserResetPass, explicitProvider = provider)
            }
        )
    }

    if (showResetAccPass) {
        ConfirmationDialog(
            title = if (isEarthlink) {
                if (currentLang == "ar") "تأكيد تغيير كلمة مرور حساب PPPoE" else "Confirm PPPoE Account Password Change"
            } else {
                if (currentLang == "ar") "تأكيد تغيير كلمة مرور المشترك" else "Confirm Subscriber Password Change"
            },
            message = if (isEarthlink) {
                if (currentLang == "ar") "هل أنت متأكد من رغبتك في تغيير كلمة مرور اشتراك الـ PPPoE للمشترك $userId؟" else "Are you sure you want to change the PPPoE broadband password for $userId?"
            } else {
                if (currentLang == "ar") "هل أنت متأكد من رغبتك في تغيير كلمة مرور المشترك $userId؟" else "Are you sure you want to change the password for subscriber $userId?"
            },
            needsPasswordField = false,
            onCancel = { showResetAccPass = false },
            onConfirm = {
                showResetAccPass = false
                viewModel.changeAccountPassword(userIndex, userId, inputAccResetPass, explicitProvider = provider)
            }
        )
    }

    Dialog(onDismissRequest = onClose) {
        CompositionLocalProvider(
            LocalLayoutDirection provides (if (currentLang == "ar") LayoutDirection.Rtl else LayoutDirection.Ltr)
        ) {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp)
                    .verticalScroll(rememberScrollState()),
                shape = RoundedCornerShape(24.dp)
            ) {
                Column(
                    modifier = Modifier.padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = if (isEarthlink) {
                                if (currentLang == "ar") "أدوات كلمة المرور" else "Password Tools"
                            } else {
                                if (currentLang == "ar") "تعديل كلمة المرور" else "Edit Password"
                            },
                            fontWeight = FontWeight.Bold,
                            fontSize = 20.sp
                        )
                        IconButton(onClick = onClose) {
                            Icon(
                                imageVector = Icons.Filled.Close,
                                contentDescription = if (currentLang == "ar") "إغلاق" else "Close"
                            )
                        }
                    }

                    if (error != null) {
                        Surface(
                            color = Color(0xFFFF453A).copy(alpha = 0.15f),
                            shape = RoundedCornerShape(8.dp),
                            border = BorderStroke(1.dp, Color(0xFFFF453A)),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = error ?: "",
                                color = Color(0xFFFF453A),
                                modifier = Modifier.padding(10.dp),
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium
                            )
                        }
                    }

                    if (success != null) {
                        Surface(
                            color = Color(0xFF30D158).copy(alpha = 0.15f),
                            shape = RoundedCornerShape(8.dp),
                            border = BorderStroke(1.dp, Color(0xFF30D158)),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = success ?: "",
                                color = Color(0xFF30D158),
                                modifier = Modifier.padding(10.dp),
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium
                            )
                        }
                    }

                    HorizontalDivider()

                    // --- Part 1: Portal Password (EarthLink-only) ---
                    if (isEarthlink) {
                        Text(
                            text = if (currentLang == "ar") "بيانات مرور بوابة المستخدم" else "User Portal Credentials",
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 14.sp
                        )
                        val rUser = revealedUser
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (rUser == null) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(16.dp),
                                        strokeWidth = 2.dp,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                    Text(
                                        text = if (currentLang == "ar") "جاري جلب كلمة المرور..." else "Fetching password...",
                                        color = Color(0xFF8E8E93),
                                        fontSize = 14.sp
                                    )
                                }
                            } else {
                                val isEmpty = rUser.isBlank()
                                val displayText = if (isEmpty) {
                                    if (currentLang == "ar") "لا يوجد" else "None"
                                } else {
                                    rUser
                                }
                                Text(
                                    text = if (currentLang == "ar") "كلمة المرور: $displayText" else "Password: $displayText",
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 15.sp,
                                    color = if (isEmpty) Color(0xFF8E8E93) else MaterialTheme.colorScheme.primary
                                )
                            }
                        }

Text(
                            text = if (currentLang == "ar") "حفظ كلمة مرور البوابة" else "Save portal password",
                            fontSize = 17.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(bottom = 2.dp)
                        )
                        OutlinedTextField(
                            value = inputUserResetPass,
                            onValueChange = { inputUserResetPass = it },
                            label = { Text(if (currentLang == "ar") "كلمة مرور البوابة الجديدة" else "New Portal Pass") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Button(
                            onClick = { showResetUserPass = true },
                            enabled = inputUserResetPass.isNotEmpty() && !isActionLoading,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF90CAF9)),
                            shape = RoundedCornerShape(24.dp)
                        ) {
                            Text(
                                text = if (currentLang == "ar") "حفظ" else "Save",
                                color = Color.White,
                                fontSize = 18.sp,
                                fontWeight = FontWeight.Bold
                            )
}

                    }

                    // --- Part 2: Broadband Account ---
                    Text(
                        text = if (isEarthlink) {
                            if (currentLang == "ar") "حساب الاشتراك المنزلي (PPPoE)" else "Broadband account (PPPoE)"
                        } else {
                            if (currentLang == "ar") "كلمة مرور المشترك" else "Subscriber Password"
                        },
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 14.sp
                    )
                    val rAcc = revealedAcc
                    if (isEarthlink) {
                        Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (rAcc == null) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    strokeWidth = 2.dp,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                Text(
                                    text = if (currentLang == "ar") "جاري جلب كلمة مرور خط PPPoE..." else "Fetching PPPoE password...",
                                    color = Color(0xFF8E8E93),
                                    fontSize = 14.sp
                                )
                            }
                        } else {
                            val isEmpty = rAcc.isBlank()
                            val displayText = if (isEmpty) {
                                if (currentLang == "ar") "لا يوجد" else "None"
                            } else {
                                rAcc
                            }
                            Text(
                                text = if (currentLang == "ar") "كلمة المرور: $displayText" else "Password: $displayText",
                                fontWeight = FontWeight.Bold,
                                fontSize = 15.sp,
                                color = if (isEmpty) Color(0xFF8E8E93) else MaterialTheme.colorScheme.primary
                            )
                        }
                        }
                    }

                    Text(
                            text = if (isEarthlink) {
                                if (currentLang == "ar") "حفظ كلمة مرور الخط" else "Save line password"
                            } else {
                                if (currentLang == "ar") "تعديل كلمة المرور" else "Change password"
                            },
                            fontSize = 17.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(bottom = 2.dp)
                        )
                        OutlinedTextField(
                            value = inputAccResetPass,
                            onValueChange = { inputAccResetPass = it },
                            label = {
                                Text(
                                    if (isEarthlink) {
                                        if (currentLang == "ar") "كلمة مرور الخط الجديدة" else "New Line Pass"
                                    } else {
                                        if (currentLang == "ar") "كلمة المرور الجديدة" else "New Password"
                                    }
                                )
                            },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        // Same pill as the Renew action (UserDetailScreenV2), so the app has one
                        // button language rather than a Material default next to it.
                        Button(
                            onClick = { showResetAccPass = true },
                            enabled = inputAccResetPass.isNotEmpty() && !isActionLoading,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF90CAF9)),
                            shape = RoundedCornerShape(24.dp)
                        ) {
                            Text(
                                text = if (currentLang == "ar") "حفظ" else "Save",
                                color = Color.White,
                                fontSize = 18.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                }
            }
        }
    }
}

// --- LOCAL ROOM ACCOUNTS BILLING SCREEN ---
