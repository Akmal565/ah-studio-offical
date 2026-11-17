package com.example.auth

import android.content.Context
import android.util.Log
import androidx.credentials.ClearCredentialStateRequest
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.GetCredentialResponse
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialException
import com.example.BuildConfig
import com.example.data.local.AccountDao
import com.example.data.local.AppDatabase
import com.example.data.local.OAuthConnectionDao
import com.example.data.local.OAuthConnectionEntity
import com.example.data.local.UserAccountEntity
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom

sealed class AuthResult {
  data class Success(val user: UserAccountEntity) : AuthResult()
  data class Error(val message: String) : AuthResult()
  object Cancelled : AuthResult()
}

/**
 * Centralised OAuth scope constants for the platforms we ship first-class support for.
 * Kept here so a scope change never has to be hunted down across the file.
 */
private object OAuthScopes {
  const val YOUTUBE_UPLOAD = "https://www.googleapis.com/auth/youtube.upload"
  const val TIKTOK_CREATOR = "video.upload,user.info.basic"
  const val INSTAGRAM_BASIC = "instagram_basic,instagram_content_publish"
  const val TWITTER_RW = "tweet.read,tweet.write"
}

data class StorageBreakdown(
  val cacheBytes: Long,
  val internalFilesBytes: Long,
  val exportFilesBytes: Long,
  val totalStorageBytes: Long
) {
  val formattedTotal: String get() = formatBytes(totalStorageBytes)
  val formattedCache: String get() = formatBytes(cacheBytes)
  val formattedExports: String get() = formatBytes(exportFilesBytes)

  companion object {
    fun formatBytes(bytes: Long): String {
      if (bytes <= 0L) return "0 KB"
      val kb = bytes / 1024.0
      val mb = kb / 1024.0
      val gb = mb / 1024.0
      return when {
        gb >= 1.0 -> String.format("%.2f GB", gb)
        mb >= 1.0 -> String.format("%.1f MB", mb)
        else -> String.format("%.1f KB", kb)
      }
    }
  }
}

class AuthManager private constructor(private val appContext: Context) {
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val db = AppDatabase.getDatabase(appContext)
  private val accountDao: AccountDao = db.accountDao()
  private val oauthDao: OAuthConnectionDao = db.oauthConnectionDao()

  private val credentialManager = CredentialManager.create(appContext)

  val allAccounts: StateFlow<List<UserAccountEntity>> = accountDao.getAllAccounts()
    .stateIn(scope, SharingStarted.Eagerly, emptyList())

  val currentAccount: StateFlow<UserAccountEntity?> = accountDao.getCurrentAccount()
    .stateIn(scope, SharingStarted.Eagerly, null)

  val oauthConnections: StateFlow<List<OAuthConnectionEntity>> = oauthDao.getAllConnections()
    .stateIn(scope, SharingStarted.Eagerly, emptyList())

  private val _isLoading = MutableStateFlow(false)
  val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

  private val _authError = MutableStateFlow<String?>(null)
  val authError: StateFlow<String?> = _authError.asStateFlow()

  private val _storageBreakdown = MutableStateFlow(StorageBreakdown(0L, 0L, 0L, 0L))
  val storageBreakdown: StateFlow<StorageBreakdown> = _storageBreakdown.asStateFlow()

  init {
    scope.launch {
      calculateRealStorageUsage()
    }
  }

  suspend fun signInWithGoogle(activityContext: Context): AuthResult = withContext(Dispatchers.IO) {
    _isLoading.value = true
    _authError.value = null
    try {
      val googleIdOption = GetGoogleIdOption.Builder()
        .setFilterByAuthorizedAccounts(false)
        .setServerClientId(BuildConfig.OAUTH_CLIENT_ID)
        .setAutoSelectEnabled(false)
        .build()

      val request = GetCredentialRequest.Builder()
        .addCredentialOption(googleIdOption)
        .build()

      val result: GetCredentialResponse = credentialManager.getCredential(
        context = activityContext,
        request = request
      )

      val credential = result.credential
      if (credential is CustomCredential && credential.type == GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL) {
        val googleIdTokenCredential = GoogleIdTokenCredential.createFrom(credential.data)
        val idToken = googleIdTokenCredential.idToken
        // Accounts are stored locally (Room). The Google credential still gives us the real
        // profile client-side; there is no server-side Firebase Auth round-trip.
        val entity = upsertGoogleAccount(googleIdTokenCredential, customIdToken = idToken)
        // Automatically link YouTube if user signs in with Google
        oauthDao.saveConnection(
          OAuthConnectionEntity(
            platformId = "youtube",
            platformName = "YouTube Studio",
            platformIcon = "🔴",
            accountHandle = entity.email ?: entity.displayName ?: "Connected Account",
            accountId = entity.uid,
            accessToken = idToken,
            grantedScopes = OAuthScopes.YOUTUBE_UPLOAD,
            connectedAtTimestamp = System.currentTimeMillis(),
            isConnected = true
          )
        )
        _isLoading.value = false
        return@withContext AuthResult.Success(entity)
      } else {
        _isLoading.value = false
        _authError.value = "Unsupported credential received"
        return@withContext AuthResult.Error("Unexpected credential type")
      }
    } catch (e: GetCredentialCancellationException) {
      _isLoading.value = false
      return@withContext AuthResult.Cancelled
    } catch (e: Exception) {
      _isLoading.value = false
      val msg = e.localizedMessage ?: "Google Sign-In failed"
      _authError.value = msg
      Log.e("AuthManager", "Google Sign-In failed", e)
      return@withContext AuthResult.Error(msg)
    }
  }

  suspend fun signInWithEmail(email: String, password: String): AuthResult = withContext(Dispatchers.IO) {
    _isLoading.value = true
    _authError.value = null
    try {
      val normalizedEmail = email.trim().lowercase()
      if (!localCredentialExists(normalizedEmail)) {
        throw IllegalStateException("No account found for this email on this device. Register first or sign in with Google.")
      }
      if (!verifyLocalPassword(normalizedEmail, password)) {
        throw IllegalStateException("Incorrect password for $normalizedEmail")
      }
      val entity = upsertEmailAccount(normalizedEmail)
      _isLoading.value = false
      AuthResult.Success(entity)
    } catch (e: Exception) {
      _isLoading.value = false
      val msg = e.localizedMessage ?: "Sign in failed"
      _authError.value = msg
      AuthResult.Error(msg)
    }
  }

  suspend fun registerWithEmail(email: String, password: String, displayName: String): AuthResult = withContext(Dispatchers.IO) {
    _isLoading.value = true
    _authError.value = null
    try {
      val normalizedEmail = email.trim().lowercase()
      if (normalizedEmail.isBlank() || !normalizedEmail.contains("@")) {
        throw IllegalStateException("Please enter a valid email address")
      }
      if (password.length < 6) {
        throw IllegalStateException("Password must be at least 6 characters")
      }
      if (localCredentialExists(normalizedEmail)) {
        throw IllegalStateException("An account with this email already exists on this device")
      }
      storeLocalPassword(normalizedEmail, password)
      val entity = upsertEmailAccount(normalizedEmail, displayName = displayName.trim().ifBlank { normalizedEmail.substringBefore("@") })
      _isLoading.value = false
      AuthResult.Success(entity)
    } catch (e: Exception) {
      _isLoading.value = false
      val msg = e.localizedMessage ?: "Registration failed"
      _authError.value = msg
      AuthResult.Error(msg)
    }
  }

  suspend fun sendPasswordReset(email: String): Result<Unit> = withContext(Dispatchers.IO) {
    // Accounts live on this device only; there is no email backend to deliver a reset link.
    Result.failure(IllegalStateException("Password reset needs an email backend, which this build does not include. Sign in with Google or register a new account."))
  }

  suspend fun updateProfile(displayName: String, bio: String, customHandle: String): Result<Unit> = withContext(Dispatchers.IO) {
    try {
      val current = currentAccount.value ?: return@withContext Result.failure(IllegalStateException("No active account"))
      accountDao.updateProfileInfo(current.uid, displayName, bio, customHandle)
      Result.success(Unit)
    } catch (e: Exception) {
      Result.failure(e)
    }
  }

  suspend fun switchAccount(uid: String) = withContext(Dispatchers.IO) {
    val target = accountDao.getAccountByUid(uid) ?: return@withContext
    accountDao.setActiveAccount(uid)
  }

  suspend fun removeAccount(uid: String) = withContext(Dispatchers.IO) {
    val isCur = currentAccount.value?.uid == uid
    accountDao.deleteAccount(uid)
    if (isCur) {
      val remaining = accountDao.getAllAccounts()
    }
  }

  suspend fun signOut() = withContext(Dispatchers.IO) {
    _isLoading.value = true
    try {
      credentialManager.clearCredentialState(ClearCredentialStateRequest())
      accountDao.clearActiveAccount()
    } catch (e: Exception) {
      Log.e("AuthManager", "Sign out error", e)
    } finally {
      _isLoading.value = false
    }
  }

  suspend fun disconnectOAuthPlatform(platformId: String) = withContext(Dispatchers.IO) {
    oauthDao.disconnectPlatform(platformId)
  }

  /**
   * Creates or refreshes the local account for a signed-in Google credential and makes it
   * the active account. uid is derived from the Google account id so repeated sign-ins
   * resolve to the same Room row.
   */
  private suspend fun upsertGoogleAccount(
    credential: GoogleIdTokenCredential,
    customIdToken: String? = null
  ): UserAccountEntity {
    val idToken = customIdToken ?: credential.idToken
    val uid = "google_" + sha256(credential.id.ifBlank { idToken }).take(24)
    val email = credential.id.ifBlank { "${uid.take(12)}@creator.local" }
    val displayName = credential.displayName?.ifBlank { null } ?: email.substringBefore("@")
    val photoUrl = credential.profilePictureUri?.toString()
    return upsertAccountEntity(
      uid = uid,
      email = email,
      displayName = displayName,
      photoUrl = photoUrl,
      providerId = "google.com",
      idToken = idToken
    )
  }

  /** Creates or refreshes the local account for an email/password sign-in. */
  private suspend fun upsertEmailAccount(email: String, displayName: String? = null): UserAccountEntity {
    val uid = "local_" + sha256(email).take(24)
    val existing = accountDao.getAccountByUid(uid)
    return upsertAccountEntity(
      uid = uid,
      email = email,
      displayName = displayName ?: existing?.displayName ?: email.substringBefore("@"),
      photoUrl = existing?.photoUrl,
      providerId = "local.email",
      idToken = existing?.idToken
    )
  }

  private suspend fun upsertAccountEntity(
    uid: String,
    email: String,
    displayName: String,
    photoUrl: String?,
    providerId: String,
    idToken: String?
  ): UserAccountEntity {
    val colorPalette = listOf(
      0xFF00E5FF, 0xFF9333EA, 0xFF10B981, 0xFFF59E0B, 0xFFEC4899, 0xFF3B82F6
    )
    val colorIndex = kotlin.math.abs(uid.hashCode()) % colorPalette.size
    val avatarColor = colorPalette[colorIndex]

    val existing = accountDao.getAccountByUid(uid)
    val entity = UserAccountEntity(
      uid = uid,
      email = email,
      displayName = displayName,
      photoUrl = photoUrl,
      providerId = providerId,
      bio = existing?.bio ?: "Mobile Creator & Video Specialist",
      customHandle = existing?.customHandle ?: "@${email.substringBefore("@")}",
      lastActiveTimestamp = System.currentTimeMillis(),
      isCurrent = true,
      idToken = idToken ?: existing?.idToken,
      avatarColor = avatarColor
    )

    accountDao.insertOrUpdateAccount(entity)
    accountDao.setActiveAccount(uid)
    return entity
  }

  // ---- Device-local email/password credential store -------------------------------
  // With no backend, email/password accounts authenticate against this device only.
  // Passwords are stored as salted, iterated SHA-256 hashes (never in plain text).

  private val localAuthPrefs
    get() = appContext.getSharedPreferences("ah_local_auth", Context.MODE_PRIVATE)

  private fun localCredentialExists(email: String): Boolean =
    localAuthPrefs.contains("cred:$email")

  private fun storeLocalPassword(email: String, password: String) {
    val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
    val record = JSONObject().apply {
      put("salt", salt.joinToString("") { "%02x".format(it) })
      put("hash", hashPassword(password, salt))
    }
    localAuthPrefs.edit().putString("cred:$email", record.toString()).apply()
  }

  private fun verifyLocalPassword(email: String, password: String): Boolean {
    val raw = localAuthPrefs.getString("cred:$email", null) ?: return false
    return runCatching {
      val record = JSONObject(raw)
      val salt = record.getString("salt").chunked(2).map { it.toInt(16).toByte() }.toByteArray()
      hashPassword(password, salt) == record.getString("hash")
    }.getOrDefault(false)
  }

  private fun hashPassword(password: String, salt: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-256")
    digest.update(salt)
    var hash = digest.digest(password.toByteArray(Charsets.UTF_8))
    repeat(4096) { hash = digest.digest(hash) }
    return hash.joinToString("") { "%02x".format(it) }
  }

  private fun sha256(value: String): String =
    MessageDigest.getInstance("SHA-256")
      .digest(value.toByteArray(Charsets.UTF_8))
      .joinToString("") { "%02x".format(it) }

  suspend fun calculateRealStorageUsage(): StorageBreakdown = withContext(Dispatchers.IO) {
    val cacheSize = getFolderSize(appContext.cacheDir) + getFolderSize(appContext.codeCacheDir)
    val filesSize = getFolderSize(appContext.filesDir)
    val externalSize = appContext.getExternalFilesDir(null)?.let { getFolderSize(it) } ?: 0L
    val total = cacheSize + filesSize + externalSize

    val breakdown = StorageBreakdown(
      cacheBytes = cacheSize,
      internalFilesBytes = filesSize,
      exportFilesBytes = externalSize,
      totalStorageBytes = total
    )
    _storageBreakdown.value = breakdown
    breakdown
  }

  suspend fun clearRealAppCache(): Long = withContext(Dispatchers.IO) {
    val initialCache = getFolderSize(appContext.cacheDir)
    deleteDirectoryContents(appContext.cacheDir)
    deleteDirectoryContents(appContext.codeCacheDir)
    calculateRealStorageUsage()
    initialCache
  }

  private fun getFolderSize(file: File?): Long {
    if (file == null || !file.exists()) return 0L
    if (file.isFile) return file.length()
    var size = 0L
    val children = file.listFiles() ?: return 0L
    for (child in children) {
      size += getFolderSize(child)
    }
    return size
  }

  private fun deleteDirectoryContents(file: File?): Boolean {
    if (file == null || !file.exists()) return false
    val children = file.listFiles() ?: return false
    var allDeleted = true
    for (child in children) {
      if (child.isDirectory) {
        deleteDirectoryContents(child)
      }
      if (!child.delete()) {
        allDeleted = false
      }
    }
    return allDeleted
  }

  companion object {
    @Volatile
    private var INSTANCE: AuthManager? = null

    fun getInstance(context: Context): AuthManager {
      return INSTANCE ?: synchronized(this) {
        INSTANCE ?: AuthManager(context.applicationContext).also { INSTANCE = it }
      }
    }
  }
}
