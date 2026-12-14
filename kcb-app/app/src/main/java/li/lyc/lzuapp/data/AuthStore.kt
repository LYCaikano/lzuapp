package li.lyc.lzuapp.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import li.lyc.lzuapp.util.parseCsvList
import li.lyc.lzuapp.util.parseCsvSet
import java.security.KeyStore
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.BadPaddingException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

private val Context.dataStore by preferencesDataStore(name = "auth")

/** 纯 JVM AES-256-GCM 编解码器（信封加密数据层，不走 Keystore Binder IPC）。 */
internal object EnvelopeCodec {
    private const val GCM_IV_LEN = 12
    private const val GCM_TAG_LEN = 16
    private const val GCM_TAG_BITS = 128
    private val random = SecureRandom()

    fun generateDek(): SecretKey {
        val raw = ByteArray(32).also(random::nextBytes)
        return SecretKeySpec(raw, "AES")
    }

    fun encrypt(plain: ByteArray, key: SecretKey): ByteArray {
        val iv = ByteArray(GCM_IV_LEN).also(random::nextBytes)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
        return iv + cipher.doFinal(plain)
    }

    fun decrypt(ivAndCiphertext: ByteArray, key: SecretKey): ByteArray {
        require(ivAndCiphertext.size >= GCM_IV_LEN + GCM_TAG_LEN) { "GCM ciphertext is too short" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            key,
            GCMParameterSpec(GCM_TAG_BITS, ivAndCiphertext, 0, GCM_IV_LEN),
        )
        return cipher.doFinal(ivAndCiphertext, GCM_IV_LEN, ivAndCiphertext.size - GCM_IV_LEN)
    }
}

/**
 * 敏感字段 at-rest 信封加密：
 * - KEK：Android Keystore AES-256-GCM 硬件密钥（不可导出），仅用于包裹/解包一次 256 位随机 DEK（"k1:"）
 * - DEK：纯软件 AES-256-GCM 密钥（"v2:"），每个进程冷启动只需 1 次 Keystore IPC 解包 DEK，
 *   后续 14+ 字段全部在内存中亚毫秒级加解密，彻底消除冷启动逐字段 Keystore IPC 卡顿。
 * - 向后兼容："v1:"（旧版逐字段 Keystore 密文）与无前缀历史明文均可无缝读取，
 *   并在后台由 migrateEncryption() 一次性升级为 "v2:"。
 */
private object CryptoBox {
    private const val KEY_ALIAS = "lzu_auth_key"
    private const val V1_PREFIX = "v1:"
    private const val V2_PREFIX = "v2:"
    private const val WRAP_PREFIX = "k1:"

    // Keystore load/getEntry 是 IPC 调用，开销大；SecretKey 句柄可安全复用，只初始化一次
    private val kek: SecretKey by lazy {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.secretKey ?: run {
            val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            gen.init(
                KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build(),
            )
            gen.generateKey()
        }
    }

    private val dekLock = Any()
    @Volatile private var cachedWrappedDek: String? = null
    @Volatile private var cachedDek: SecretKey? = null

    /** 解密结果记忆化：密文→明文是纯函数，按密文缓存避免重复解密。 */
    private val decCache = ConcurrentHashMap<String, String>(32)

    /** 退出登录时清空解密缓存与内存 DEK，避免凭据滞留内存。 */
    fun clearCache() {
        decCache.clear()
        synchronized(dekLock) {
            cachedWrappedDek = null
            cachedDek = null
        }
    }

    fun isV2(stored: String?): Boolean = stored.isNullOrEmpty() || stored.startsWith(V2_PREFIX)

    fun hasValidWrappedDek(wrappedDek: String?): Boolean =
        !wrappedDek.isNullOrEmpty() && wrappedDek.startsWith(WRAP_PREFIX)

    /** 使用 AndroidKeyStore KEK 解包进程级 DEK（每进程仅 1 次 Keystore IPC）。 */
    fun resolveDek(wrappedDek: String?): SecretKey? {
        if (!hasValidWrappedDek(wrappedDek)) return null
        val target = wrappedDek!!
        if (cachedWrappedDek == target) cachedDek?.let { return it }
        return synchronized(dekLock) {
            if (cachedWrappedDek == target) cachedDek?.let { return it }
            try {
                val rawDek = decryptBytesWithKek(target.removePrefix(WRAP_PREFIX))
                require(rawDek.size == 32) { "DEK length mismatch" }
                val key = SecretKeySpec(rawDek, "AES")
                cachedWrappedDek = target
                cachedDek = key
                key
            } catch (e: Exception) {
                android.util.Log.e("CryptoBox", "unwrap DEK failed", e)
                null
            }
        }
    }

    /** 生成新的随机 256 位 DEK 并使用 AndroidKeyStore KEK 加密包裹。 */
    fun createWrappedDek(): Pair<String, SecretKey> = synchronized(dekLock) {
        try {
            val dek = EnvelopeCodec.generateDek()
            val wrapped = WRAP_PREFIX + encryptBytesWithKek(dek.encoded)
            cachedWrappedDek = wrapped
            cachedDek = dek
            wrapped to dek
        } catch (e: Exception) {
            android.util.Log.e("CryptoBox", "wrap DEK failed", e)
            throw IllegalStateException("敏感信息加密失败，未写入存储", e)
        }
    }

    private fun encryptBytesWithKek(plain: ByteArray): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, kek)
        return Base64.encodeToString(cipher.iv + cipher.doFinal(plain), Base64.NO_WRAP)
    }

    private fun decryptBytesWithKek(b64: String): ByteArray {
        val raw = Base64.decode(b64, Base64.NO_WRAP)
        require(raw.size >= 28) { "GCM ciphertext is too short" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, kek, GCMParameterSpec(128, raw, 0, 12))
        return cipher.doFinal(raw, 12, raw.size - 12)
    }

    fun enc(plain: String, dek: SecretKey): String {
        if (plain.isEmpty()) return plain
        return try {
            val cipherBytes = EnvelopeCodec.encrypt(plain.toByteArray(Charsets.UTF_8), dek)
            V2_PREFIX + Base64.encodeToString(cipherBytes, Base64.NO_WRAP)
        } catch (e: Exception) {
            android.util.Log.e("CryptoBox", "enc failed", e)
            throw IllegalStateException("敏感信息加密失败，未写入存储", e)
        }
    }

    private fun decryptV2Strict(stored: String, dek: SecretKey): String {
        decCache[stored]?.let { return it }
        val raw = Base64.decode(stored.removePrefix(V2_PREFIX), Base64.NO_WRAP)
        val plain = String(EnvelopeCodec.decrypt(raw, dek), Charsets.UTF_8)
        cachePlain(stored, plain)
        return plain
    }

    private fun decryptV1Strict(stored: String): String {
        decCache[stored]?.let { return it }
        val plain = String(decryptBytesWithKek(stored.removePrefix(V1_PREFIX)), Charsets.UTF_8)
        cachePlain(stored, plain)
        return plain
    }

    private fun cachePlain(stored: String, plain: String) {
        if (decCache.size > 256) decCache.clear()
        decCache[stored] = plain
    }

    fun dec(stored: String, dek: SecretKey?): String {
        if (stored.isEmpty()) return ""
        decCache[stored]?.let { return it }
        return when {
            stored.startsWith(V2_PREFIX) -> {
                val key = dek ?: return ""
                try {
                    decryptV2Strict(stored, key)
                } catch (e: Exception) {
                    // 解密失败（暂时性故障）不缓存空值，避免把"未登录"状态固化
                    android.util.Log.e("CryptoBox", "dec v2 failed", e)
                    ""
                }
            }
            stored.startsWith(V1_PREFIX) -> {
                try {
                    decryptV1Strict(stored)
                } catch (e: Exception) {
                    android.util.Log.e("CryptoBox", "dec v1 failed", e)
                    ""
                }
            }
            else -> stored
        }
    }

    fun migrate(stored: String, dek: SecretKey): String {
        if (stored.isEmpty()) return stored
        return when {
            stored.startsWith(V2_PREFIX) -> try {
                decryptV2Strict(stored, dek)
                stored
            } catch (_: BadPaddingException) {
                enc(stored, dek)
            } catch (_: IllegalArgumentException) {
                enc(stored, dek)
            }
            stored.startsWith(V1_PREFIX) -> {
                val plain = try {
                    decryptV1Strict(stored)
                } catch (_: BadPaddingException) {
                    // 旧版本曾把以 v1: 开头的明文原样落盘；认证失败时按原始明文重新加密
                    stored
                } catch (_: IllegalArgumentException) {
                    stored
                }
                enc(plain, dek)
            }
            else -> enc(stored, dek)
        }
    }
}

/**
 * 登录态存储（DataStore）
 */
class AuthStore(private val context: Context) {

    companion object {
        private val KEY_USERNAME = stringPreferencesKey("username")
        private val KEY_PASSWORD = stringPreferencesKey("password")
        private val KEY_DEVICE_ID = stringPreferencesKey("device_id")
        private val KEY_LOGIN_TOKEN = stringPreferencesKey("login_token")
        private val KEY_GATEWAY_TOKEN = stringPreferencesKey("gateway_token")
        private val KEY_ACCESS_TOKEN = stringPreferencesKey("access_token")
        private val KEY_ACCESS_EXPIRY = longPreferencesKey("access_expiry")
        private val KEY_USER_NAME = stringPreferencesKey("user_name")
        private val KEY_COLLEGE = stringPreferencesKey("college")
        private val KEY_XYKH = stringPreferencesKey("xykh")
        private val KEY_LAST_SYNC = longPreferencesKey("last_sync")
        private val KEY_SKIP_CAPTCHA = stringPreferencesKey("session_id")
        private val KEY_THEME_MODE = stringPreferencesKey("theme_mode")
        private val KEY_THEME_COLOR = stringPreferencesKey("theme_color")
        private val KEY_ET_TOKEN = stringPreferencesKey("et_token")
        private val KEY_ET_EXPIRY = longPreferencesKey("et_expiry")
        // 学生评教（jwqe）accessToken：无固定 TTL，靠 401/授权失效驱动刷新
        private val KEY_JWQE_TOKEN = stringPreferencesKey("jwqe_token")
        private val KEY_YKT_ACC_NUM = stringPreferencesKey("ykt_acc_num")
        private val KEY_YKT_EPID = stringPreferencesKey("ykt_epid")
        private val KEY_YKT_CARD_ACC_NUM = stringPreferencesKey("ykt_card_acc_num")
        private val KEY_YKT_ACC_NAME = stringPreferencesKey("ykt_acc_name")
        // 校园网（深澜 Srun Portal）凭据与自动登录开关
        private val KEY_NET_USERNAME = stringPreferencesKey("net_username")
        private val KEY_NET_PASSWORD = stringPreferencesKey("net_password")
        private val KEY_NET_ACCOUNT_TYPE = stringPreferencesKey("net_account_type")
        private val KEY_NET_AUTO_LOGIN = booleanPreferencesKey("net_auto_login")
        // 校园网多账户：JSON 数组（密码逐个加密）+ 当前账户 id（自动登录/设备管理用）
        private val KEY_NET_ACCOUNTS = stringPreferencesKey("net_accounts")
        private val KEY_NET_ACTIVE = stringPreferencesKey("net_active")
        // 用户协议：记录已同意协议的学号（永久免弹，换号重新确认）
        private val KEY_AGREEMENT_USER = stringPreferencesKey("agreement_user")
        private val KEY_AMAP_API_KEY = stringPreferencesKey("amap_api_key")
        private val KEY_APP_ORDER = stringPreferencesKey("app_order")
        private val KEY_HIDDEN_APPS = stringPreferencesKey("hidden_apps")
        // 应用更新设置：默认开启启动自动检查更新、默认关闭 Beta 预发布版检查与手动镜像开关
        private val KEY_AUTO_CHECK_UPDATE = booleanPreferencesKey("auto_check_update")
        private val KEY_CHECK_BETA_UPDATE = booleanPreferencesKey("check_beta_update")
        private val KEY_USE_LZU_MIRROR = booleanPreferencesKey("use_lzu_mirror")
        private val KEY_GITHUB_PROXY_ENABLED = booleanPreferencesKey("github_proxy_enabled")
        private val KEY_GITHUB_PROXY_URL = stringPreferencesKey("github_proxy_url")
        private val KEY_IGNORED_UPDATE_VERSION = stringPreferencesKey("ignored_update_version")
        // 信封加密：Keystore KEK 包裹的 256 位随机 DEK
        private val KEY_WRAPPED_DEK = stringPreferencesKey("crypto_wrapped_dek")

        private val ENCRYPTED_KEYS = listOf(
            KEY_PASSWORD, KEY_LOGIN_TOKEN, KEY_GATEWAY_TOKEN, KEY_ACCESS_TOKEN,
            KEY_USER_NAME, KEY_COLLEGE, KEY_XYKH, KEY_ET_TOKEN, KEY_YKT_ACC_NUM,
            KEY_YKT_CARD_ACC_NUM, KEY_YKT_ACC_NAME, KEY_NET_PASSWORD, KEY_JWQE_TOKEN,
            KEY_AMAP_API_KEY,
        )
    }

    /** 校园网账户（type = campus / study，见 NetRepository.AccountType.storage） */
    data class NetAccount(
        val id: String = "",
        val username: String = "",
        val password: String = "",
        val type: String = "campus",
    ) {
        override fun toString(): String =
            "NetAccount(id=$id, username=$username, password=<redacted>, type=$type)"
    }

    @Serializable
    private data class NetAccountJson(
        val id: String = "",
        val username: String = "",
        val password: String = "",
        val type: String = "campus",
    )

    private val netAccountJson = Json { ignoreUnknownKeys = true }

    data class UserInfoSnapshot(
        val userName: String,
        val college: String,
        val xykh: String,
    )

    data class AuthState(
        val username: String = "",
        val password: String = "",
        val deviceId: String = "",
        val loginToken: String = "",
        val gatewayToken: String = "",
        val accessToken: String = "",
        val accessExpiry: Long = 0L,
        val userName: String = "",
        val college: String = "",
        val xykh: String = "",
        val lastSync: Long = 0L,
        val sessionId: String = "",
        /** 主题模式（system/light/dark，见 theme.ThemeMode） */
        val themeMode: String = "system",
        /** 主题配色（blue/pink/green/gray，见 theme.ThemeColor） */
        val themeColor: String = "blue",
        /** 校园卡 etToken（JWT，约 1 天有效）与到期时间 */
        val etToken: String = "",
        val etExpiry: Long = 0L,
        /** 评教（jwqe）accessToken：无固定 TTL，失效时清缓存重新 doLogin */
        val jwqeToken: String = "",
        /** 校园卡账户缓存：accNum / EPID / 主卡卡号 / 姓名 */
        val yktAccNum: String = "",
        val yktEpid: String = "",
        val yktCardAccNum: String = "",
        val yktAccName: String = "",
        /** 校园网上网账号（不含域后缀）/ 密码 / 账号类型（campus / study）/ 自动登录开关 */
        val netUsername: String = "",
        val netPassword: String = "",
        val netAccountType: String = "campus",
        val netAutoLogin: Boolean = false,
        /** 校园网多账户列表与当前账户 id（自动登录/设备管理跟随当前账户） */
        val netAccounts: List<NetAccount> = emptyList(),
        val netActiveId: String = "",
        /** 已同意用户协议的学号（该学号登录不再弹协议窗） */
        val agreementUser: String = "",
        val amapApiKey: String = "",
        val appOrder: List<String> = emptyList(),
        val hiddenApps: Set<String> = emptySet(),
        val autoCheckUpdate: Boolean = true,
        val checkBetaUpdate: Boolean = false,
        val useLzuMirror: Boolean = false,
        val githubProxyEnabled: Boolean = false,
        val githubProxyUrl: String = "",
        val ignoredUpdateVersion: String = "",
    ) {
        val isLoggedIn: Boolean get() = loginToken.isNotEmpty() && gatewayToken.isNotEmpty()

        /** access_token 是否还有效（120 秒，留 10 秒余量） */
        val accessValid: Boolean get() = accessToken.isNotEmpty() && System.currentTimeMillis() < accessExpiry - 10_000

        /** etToken 是否还有效（留 10 分钟余量） */
        val etValid: Boolean get() = etToken.isNotEmpty() && System.currentTimeMillis() < etExpiry - 600_000

        /** 当前校园网账户：activeId 命中优先，否则列表第一个；列表为空回退旧单账户字段 */
        val activeNetAccount: NetAccount?
            get() = netAccounts.firstOrNull { it.id == netActiveId && it.username.isNotBlank() }
                ?: netAccounts.firstOrNull { it.username.isNotBlank() }
                ?: if (netUsername.isNotBlank()) NetAccount("legacy", netUsername, netPassword, netAccountType)
                else null

        override fun toString(): String =
            "AuthState(username=$username, isLoggedIn=$isLoggedIn, themeMode=$themeMode, themeColor=$themeColor)"
    }

    val state: Flow<AuthState> = context.dataStore.data.map { p ->
        val dek = CryptoBox.resolveDek(p[KEY_WRAPPED_DEK])
        AuthState(
            username = p[KEY_USERNAME].orEmpty(),
            password = CryptoBox.dec(p[KEY_PASSWORD].orEmpty(), dek),
            deviceId = p[KEY_DEVICE_ID].orEmpty(),
            loginToken = CryptoBox.dec(p[KEY_LOGIN_TOKEN].orEmpty(), dek),
            gatewayToken = CryptoBox.dec(p[KEY_GATEWAY_TOKEN].orEmpty(), dek),
            accessToken = CryptoBox.dec(p[KEY_ACCESS_TOKEN].orEmpty(), dek),
            accessExpiry = p[KEY_ACCESS_EXPIRY] ?: 0L,
            userName = CryptoBox.dec(p[KEY_USER_NAME].orEmpty(), dek),
            college = CryptoBox.dec(p[KEY_COLLEGE].orEmpty(), dek),
            xykh = CryptoBox.dec(p[KEY_XYKH].orEmpty(), dek),
            lastSync = p[KEY_LAST_SYNC] ?: 0L,
            sessionId = p[KEY_SKIP_CAPTCHA].orEmpty(),
            themeMode = p[KEY_THEME_MODE] ?: "system",
            themeColor = p[KEY_THEME_COLOR] ?: "blue",
            etToken = CryptoBox.dec(p[KEY_ET_TOKEN].orEmpty(), dek),
            etExpiry = p[KEY_ET_EXPIRY] ?: 0L,
            jwqeToken = CryptoBox.dec(p[KEY_JWQE_TOKEN].orEmpty(), dek),
            yktAccNum = CryptoBox.dec(p[KEY_YKT_ACC_NUM].orEmpty(), dek),
            yktEpid = p[KEY_YKT_EPID].orEmpty(),
            yktCardAccNum = CryptoBox.dec(p[KEY_YKT_CARD_ACC_NUM].orEmpty(), dek),
            yktAccName = CryptoBox.dec(p[KEY_YKT_ACC_NAME].orEmpty(), dek),
            netUsername = p[KEY_NET_USERNAME].orEmpty(),
            netPassword = CryptoBox.dec(p[KEY_NET_PASSWORD].orEmpty(), dek),
            netAccountType = p[KEY_NET_ACCOUNT_TYPE] ?: "campus",
            netAutoLogin = p[KEY_NET_AUTO_LOGIN] ?: false,
            netAccounts = runCatching {
                netAccountJson.decodeFromString<List<NetAccountJson>>(p[KEY_NET_ACCOUNTS].orEmpty())
                    .map { NetAccount(it.id, it.username, CryptoBox.dec(it.password, dek), it.type) }
            }.getOrElse { emptyList() },
            netActiveId = p[KEY_NET_ACTIVE].orEmpty(),
            agreementUser = p[KEY_AGREEMENT_USER].orEmpty(),
            amapApiKey = CryptoBox.dec(p[KEY_AMAP_API_KEY].orEmpty(), dek),
            appOrder = parseCsvList(p[KEY_APP_ORDER]),
            hiddenApps = parseCsvSet(p[KEY_HIDDEN_APPS]),
            autoCheckUpdate = p[KEY_AUTO_CHECK_UPDATE] ?: true,
            checkBetaUpdate = p[KEY_CHECK_BETA_UPDATE] ?: false,
            useLzuMirror = p[KEY_USE_LZU_MIRROR] ?: false,
            githubProxyEnabled = p[KEY_GITHUB_PROXY_ENABLED] ?: false,
            githubProxyUrl = p[KEY_GITHUB_PROXY_URL].orEmpty(),
            ignoredUpdateVersion = p[KEY_IGNORED_UPDATE_VERSION].orEmpty(),
        )
    }.flowOn(Dispatchers.Default) // 解密/映射不占用主线程

    /** 在同一事务内获取或初始化信封 DEK，保证密文与 KEY_WRAPPED_DEK 原子落盘。 */
    private fun ensureDek(p: MutablePreferences): SecretKey {
        val existingWrapped = p[KEY_WRAPPED_DEK]
        CryptoBox.resolveDek(existingWrapped)?.let { return it }
        // 若已有合法包裹 DEK 且库中存在其他 v2 密文，暂时性解包失败绝不能覆盖旧 DEK，否则现有凭据将永久不可读
        if (CryptoBox.hasValidWrappedDek(existingWrapped) && hasAnyV2Secret(p)) {
            throw IllegalStateException("敏感信息密钥暂不可用，未覆盖已有凭据")
        }
        val (wrapped, dek) = CryptoBox.createWrappedDek()
        p[KEY_WRAPPED_DEK] = wrapped
        return dek
    }

    private fun hasAnyV2Secret(p: Preferences): Boolean {
        if (ENCRYPTED_KEYS.any { p[it]?.startsWith("v2:") == true }) return true
        val accounts = p[KEY_NET_ACCOUNTS]?.let { raw ->
            runCatching { netAccountJson.decodeFromString<List<NetAccountJson>>(raw) }.getOrNull()
        }
        return accounts?.any { it.password.startsWith("v2:") } == true
    }

    /** 含加解密操作的 DataStore 写入统一在后台线程执行，杜绝 Keystore IPC 阻塞主线程。 */
    private suspend fun editWithCrypto(block: (MutablePreferences, SecretKey) -> Unit) {
        withContext(Dispatchers.Default) {
            context.dataStore.edit { p ->
                block(p, ensureDek(p))
            }
        }
    }

    /** 仅当当前 loginToken 仍与 [expectedLoginToken] 一致时才写入，防止退出/换号后旧请求落盘。 */
    private suspend fun editIfSessionMatches(
        expectedLoginToken: String,
        block: (MutablePreferences, SecretKey) -> Unit,
    ): Boolean = withContext(Dispatchers.Default) {
        var saved = false
        context.dataStore.edit { p ->
            val currentDek = CryptoBox.resolveDek(p[KEY_WRAPPED_DEK])
            val currentLoginToken = CryptoBox.dec(p[KEY_LOGIN_TOKEN].orEmpty(), currentDek)
            if (currentLoginToken.isEmpty() || currentLoginToken != expectedLoginToken) return@edit
            block(p, currentDek ?: ensureDek(p))
            saved = true
        }
        saved
    }

    /** 保存校园卡 etToken（默认 23 小时有效，实际 JWT 约 1 天） */
    suspend fun saveEtToken(token: String, accNum: String, expectedLoginToken: String): Boolean =
        editIfSessionMatches(expectedLoginToken) { p, dek ->
            p[KEY_ET_TOKEN] = CryptoBox.enc(token, dek)
            p[KEY_ET_EXPIRY] = System.currentTimeMillis() + 23 * 3600_000L
            p[KEY_YKT_ACC_NUM] = CryptoBox.enc(accNum, dek)
        }

    /** 保存校园卡账户缓存（EPID/主卡卡号/姓名） */
    suspend fun saveYktAccount(
        epid: String,
        cardAccNum: String,
        accName: String,
        expectedLoginToken: String,
    ): Boolean = editIfSessionMatches(expectedLoginToken) { p, dek ->
        p[KEY_YKT_EPID] = epid
        p[KEY_YKT_CARD_ACC_NUM] = CryptoBox.enc(cardAccNum, dek)
        p[KEY_YKT_ACC_NAME] = CryptoBox.enc(accName, dek)
    }

    /** 清除校园卡 token（失效时强制重换） */
    suspend fun clearEtToken() {
        context.dataStore.edit { p ->
            p.remove(KEY_ET_TOKEN)
            p.remove(KEY_ET_EXPIRY)
        }
    }

    /** 保存评教（jwqe）accessToken */
    suspend fun saveJwqeToken(token: String, expectedLoginToken: String): Boolean =
        editIfSessionMatches(expectedLoginToken) { p, dek ->
            p[KEY_JWQE_TOKEN] = CryptoBox.enc(token, dek)
        }

    /** 清除评教 token（授权失效时强制重新 doLogin） */
    suspend fun clearJwqeToken() {
        context.dataStore.edit { p -> p.remove(KEY_JWQE_TOKEN) }
    }

    /** 记录某学号已同意用户协议（该学号后续登录免弹协议窗） */
    suspend fun saveAgreementUser(username: String) {
        context.dataStore.edit { p -> p[KEY_AGREEMENT_USER] = username }
    }

    suspend fun saveAmapApiKey(value: String) {
        val key = value.trim()
        if (key.isEmpty()) {
            context.dataStore.edit { p -> p.remove(KEY_AMAP_API_KEY) }
        } else {
            editWithCrypto { p, dek -> p[KEY_AMAP_API_KEY] = CryptoBox.enc(key, dek) }
        }
    }

    suspend fun saveAppOrder(order: List<String>) {
        context.dataStore.edit { p ->
            p[KEY_APP_ORDER] = order.joinToString(",")
        }
    }

    suspend fun hideApp(appId: String) = setAppVisibility(appId, visible = false)

    suspend fun setAppVisibility(appId: String, visible: Boolean) {
        require(appId.isNotBlank())
        context.dataStore.edit { p ->
            val hidden = parseCsvSet(p[KEY_HIDDEN_APPS])
            val updated = if (visible) hidden - appId else hidden + appId
            p[KEY_HIDDEN_APPS] = updated.sorted().joinToString(",")
        }
    }

    suspend fun restoreAllApps() {
        context.dataStore.edit { p ->
            if (parseCsvSet(p[KEY_HIDDEN_APPS]).isNotEmpty()) p.remove(KEY_HIDDEN_APPS)
        }
    }

    /** 保存校园网多账户列表与当前账户（密码逐个加密进 JSON） */
    suspend fun saveNetAccounts(accounts: List<NetAccount>, activeId: String) {
        editWithCrypto { p, dek ->
            p[KEY_NET_ACCOUNTS] = netAccountJson.encodeToString(
                accounts.map { NetAccountJson(it.id, it.username, CryptoBox.enc(it.password, dek), it.type) },
            )
            p[KEY_NET_ACTIVE] = activeId
        }
    }

    /**
     * 旧单账户字段一次性迁移为多账户列表（幂等）。
     * 迁移成功后清空旧字段：防止列表里删掉该账户后被 activeNetAccount 的旧字段兜底"复活"。
     */
    suspend fun migrateNetAccounts() = withContext(Dispatchers.Default) {
        val snapshot = context.dataStore.data.first()
        if (snapshot[KEY_NET_USERNAME].isNullOrBlank()) return@withContext
        val existing = snapshot[KEY_NET_ACCOUNTS]?.let { raw ->
            runCatching { netAccountJson.decodeFromString<List<NetAccountJson>>(raw) }.getOrNull()
        }
        if (!existing.isNullOrEmpty()) return@withContext
        val s = current()
        if (s.netAccounts.isNotEmpty() || s.netUsername.isBlank()) return@withContext
        editWithCrypto { p, dek ->
            p[KEY_NET_ACCOUNTS] = netAccountJson.encodeToString(
                listOf(NetAccountJson("acc1", s.netUsername, CryptoBox.enc(s.netPassword, dek), s.netAccountType)),
            )
            p[KEY_NET_ACTIVE] = "acc1"
            p.remove(KEY_NET_USERNAME)
            p.remove(KEY_NET_PASSWORD)
            p.remove(KEY_NET_ACCOUNT_TYPE)
        }
    }

    /** 校园网自动登录开关（前台服务常驻与否） */
    suspend fun setNetAutoLogin(enabled: Boolean) {
        context.dataStore.edit { p -> p[KEY_NET_AUTO_LOGIN] = enabled }
    }

    /** 保存主题模式 */
    suspend fun setThemeMode(mode: String) {
        context.dataStore.edit { p -> p[KEY_THEME_MODE] = mode }
    }

    /** 保存主题配色 */
    suspend fun setThemeColor(color: String) {
        context.dataStore.edit { p -> p[KEY_THEME_COLOR] = color }
    }

    /** 启动时自动检查更新开关 */
    suspend fun setAutoCheckUpdate(enabled: Boolean) {
        context.dataStore.edit { p -> p[KEY_AUTO_CHECK_UPDATE] = enabled }
    }

    /** 是否同时检查 GitHub 预发布（Beta）版本（与使用 LZU 镜像源互斥） */
    suspend fun setCheckBetaUpdate(enabled: Boolean) {
        context.dataStore.edit { p ->
            p[KEY_CHECK_BETA_UPDATE] = enabled
            if (enabled) p[KEY_USE_LZU_MIRROR] = false
        }
    }

    /** 手动检查更新是否使用 LZU 镜像源（仅含最新正式版，与检查 Beta 版更新互斥） */
    suspend fun setUseLzuMirror(enabled: Boolean) {
        context.dataStore.edit { p ->
            p[KEY_USE_LZU_MIRROR] = enabled
            if (enabled) p[KEY_CHECK_BETA_UPDATE] = false
        }
    }

    /** 是否开启 GitHub 下载代理 */
    suspend fun setGithubProxyEnabled(enabled: Boolean) {
        context.dataStore.edit { p -> p[KEY_GITHUB_PROXY_ENABLED] = enabled }
    }

    /** 保存已规范化的 GitHub 代理前缀（空串表示清除） */
    suspend fun saveGithubProxyUrl(url: String) {
        context.dataStore.edit { p ->
            if (url.isBlank()) p.remove(KEY_GITHUB_PROXY_URL)
            else p[KEY_GITHUB_PROXY_URL] = url
        }
    }

    /** 记录自动检查中用户选择“忽略此版本”的版本号（下个版本出现前不再提示） */
    suspend fun setIgnoredUpdateVersion(version: String) {
        context.dataStore.edit { p ->
            if (version.isBlank()) p.remove(KEY_IGNORED_UPDATE_VERSION)
            else p[KEY_IGNORED_UPDATE_VERSION] = version
        }
    }

    suspend fun current(): AuthState = state.first()

    suspend fun saveCredentials(username: String, password: String, deviceId: String) {
        editWithCrypto { p, dek ->
            p[KEY_USERNAME] = username
            p[KEY_PASSWORD] = CryptoBox.enc(password, dek)
            p[KEY_DEVICE_ID] = deviceId
        }
    }

    suspend fun saveAuthenticatedSnapshot(
        username: String,
        password: String,
        deviceId: String,
        loginToken: String,
        gatewayToken: String,
        userInfo: UserInfoSnapshot? = null,
    ) {
        editWithCrypto { p, dek ->
            p[KEY_USERNAME] = username
            p[KEY_PASSWORD] = CryptoBox.enc(password, dek)
            p[KEY_DEVICE_ID] = deviceId
            p[KEY_LOGIN_TOKEN] = CryptoBox.enc(loginToken, dek)
            p[KEY_GATEWAY_TOKEN] = CryptoBox.enc(gatewayToken, dek)
            p.remove(KEY_ACCESS_TOKEN)
            p.remove(KEY_ACCESS_EXPIRY)
            if (userInfo != null) {
                p[KEY_USER_NAME] = CryptoBox.enc(userInfo.userName, dek)
                p[KEY_COLLEGE] = CryptoBox.enc(userInfo.college, dek)
                p[KEY_XYKH] = CryptoBox.enc(userInfo.xykh, dek)
            }
        }
    }

    suspend fun saveAccessToken(accessToken: String) {
        editWithCrypto { p, dek ->
            p[KEY_ACCESS_TOKEN] = CryptoBox.enc(accessToken, dek)
            p[KEY_ACCESS_EXPIRY] = System.currentTimeMillis() + 120_000
        }
    }

    suspend fun saveUserInfo(userName: String, college: String, xykh: String) {
        editWithCrypto { p, dek ->
            p[KEY_USER_NAME] = CryptoBox.enc(userName, dek)
            p[KEY_COLLEGE] = CryptoBox.enc(college, dek)
            p[KEY_XYKH] = CryptoBox.enc(xykh, dek)
        }
    }

    suspend fun saveSessionId(sessionId: String) {
        context.dataStore.edit { p -> p[KEY_SKIP_CAPTCHA] = sessionId }
    }

    suspend fun touchSync() {
        context.dataStore.edit { p -> p[KEY_LAST_SYNC] = System.currentTimeMillis() }
    }

    /** 快速判断是否需要从历史明文 / v1: 升级到 v2: 信封加密（已升级时零 Keystore IPC、零磁盘写入）。 */
    private fun needsMigration(p: Preferences): Boolean {
        val accounts = p[KEY_NET_ACCOUNTS]?.let { raw ->
            runCatching { netAccountJson.decodeFromString<List<NetAccountJson>>(raw) }.getOrNull()
        }
        val hasAnySecret = ENCRYPTED_KEYS.any { !p[it].isNullOrEmpty() } ||
            accounts?.any { it.password.isNotEmpty() } == true
        if (!hasAnySecret) return false
        if (!CryptoBox.hasValidWrappedDek(p[KEY_WRAPPED_DEK])) return true
        if (ENCRYPTED_KEYS.any { !CryptoBox.isV2(p[it]) }) return true
        if (accounts?.any { !CryptoBox.isV2(it.password) } == true) return true
        return false
    }

    /** 历史明文与 v1: 逐字段 Keystore 密文一次性升级为 v2: 信封密文（后台线程执行，已升级时直接跳过）。 */
    suspend fun migrateEncryption() = withContext(Dispatchers.Default) {
        try {
            val snapshot = context.dataStore.data.first()
            if (!needsMigration(snapshot)) return@withContext
            context.dataStore.edit { p ->
                if (!needsMigration(p)) return@edit
                val dek = ensureDek(p)
                ENCRYPTED_KEYS.forEach { k ->
                    val v = p[k]
                    if (!v.isNullOrEmpty()) {
                        val migrated = CryptoBox.migrate(v, dek)
                        if (migrated != v) p[k] = migrated
                    }
                }
                val accounts = p[KEY_NET_ACCOUNTS]?.let { raw ->
                    runCatching { netAccountJson.decodeFromString<List<NetAccountJson>>(raw) }.getOrNull()
                }
                if (accounts != null) {
                    val migrated = accounts.map { it.copy(password = CryptoBox.migrate(it.password, dek)) }
                    if (migrated != accounts) {
                        p[KEY_NET_ACCOUNTS] = netAccountJson.encodeToString(migrated)
                    }
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.e("AuthStore", "migrateEncryption failed, will retry next launch", e)
        }
    }

    /** 退出第一阶段：清个人数据，暂留登录令牌，避免清理过程中提前切换 UI。 */
    suspend fun clearAccountData() {
        context.dataStore.edit { p ->
            p.remove(KEY_PASSWORD)
            p.remove(KEY_USER_NAME)
            p.remove(KEY_COLLEGE)
            p.remove(KEY_XYKH)
            p.remove(KEY_LAST_SYNC)
            p.remove(KEY_ET_TOKEN)
            p.remove(KEY_ET_EXPIRY)
            p.remove(KEY_JWQE_TOKEN)
            p.remove(KEY_AMAP_API_KEY)
            p.remove(KEY_YKT_ACC_NUM)
            p.remove(KEY_YKT_EPID)
            p.remove(KEY_YKT_CARD_ACC_NUM)
            p.remove(KEY_YKT_ACC_NAME)
            p.remove(KEY_NET_USERNAME)
            p.remove(KEY_NET_PASSWORD)
            p.remove(KEY_NET_ACCOUNT_TYPE)
            p.remove(KEY_NET_AUTO_LOGIN)
            p.remove(KEY_NET_ACCOUNTS)
            p.remove(KEY_NET_ACTIVE)
        }
        CryptoBox.clearCache()
    }

    /** 退出最后阶段：撤销登录态并清除短信会话。 */
    suspend fun clearLoginState() {
        context.dataStore.edit { p ->
            p.remove(KEY_LOGIN_TOKEN)
            p.remove(KEY_GATEWAY_TOKEN)
            p.remove(KEY_ACCESS_TOKEN)
            p.remove(KEY_ACCESS_EXPIRY)
            p.remove(KEY_SKIP_CAPTCHA)
        }
        CryptoBox.clearCache()
    }

    /** 仅保留 username 供下次登录预填。 */
    suspend fun logout() {
        clearAccountData()
        clearLoginState()
    }
}
