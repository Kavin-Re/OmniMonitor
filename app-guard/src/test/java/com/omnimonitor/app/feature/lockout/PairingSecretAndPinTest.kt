package com.omnimonitor.app.feature.lockout

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.omnimonitor.app.core.database.AppDatabase
import java.io.InputStream
import java.io.OutputStream
import java.security.Key
import java.security.KeyStoreSpi
import java.security.Provider
import java.security.SecureRandom
import java.security.Security
import java.security.cert.Certificate
import java.security.spec.AlgorithmParameterSpec
import java.util.Collections
import java.util.Date
import java.util.Enumeration
import javax.crypto.KeyGeneratorSpi
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Stands in for the Android Keystore, which does not exist off a device. */
class FakeKeystoreProvider : Provider("AndroidKeyStore", 1.0, "test") {
    init {
        put("KeyStore.AndroidKeyStore", Store::class.java.name)
        put("KeyGenerator.AES", Generator::class.java.name)
    }

    class Generator : KeyGeneratorSpi() {
        private var alias = ""
        override fun engineInit(random: SecureRandom?) = Unit
        override fun engineInit(keysize: Int, random: SecureRandom?) = Unit
        override fun engineInit(params: AlgorithmParameterSpec, random: SecureRandom?) {
            alias = (params as android.security.keystore.KeyGenParameterSpec).keystoreAlias
        }
        override fun engineGenerateKey(): SecretKey =
            SecretKeySpec(ByteArray(32).also { SecureRandom().nextBytes(it) }, "AES").also { keys[alias] = it }
    }

    class Store : KeyStoreSpi() {
        override fun engineGetKey(alias: String, password: CharArray?): Key? = keys[alias]
        override fun engineGetCertificateChain(alias: String?): Array<Certificate>? = null
        override fun engineGetCertificate(alias: String?): Certificate? = null
        override fun engineGetCreationDate(alias: String?): Date? = null
        override fun engineSetKeyEntry(alias: String?, key: Key?, password: CharArray?, chain: Array<out Certificate>?) = Unit
        override fun engineSetKeyEntry(alias: String?, key: ByteArray?, chain: Array<out Certificate>?) = Unit
        override fun engineSetCertificateEntry(alias: String?, cert: Certificate?) = Unit
        override fun engineDeleteEntry(alias: String?) = Unit
        override fun engineAliases(): Enumeration<String> = Collections.enumeration(keys.keys)
        override fun engineContainsAlias(alias: String?) = alias in keys
        override fun engineSize() = keys.size
        override fun engineIsKeyEntry(alias: String?) = alias in keys
        override fun engineIsCertificateEntry(alias: String?) = false
        override fun engineGetCertificateAlias(cert: Certificate?): String? = null
        override fun engineStore(stream: OutputStream?, password: CharArray?) = Unit
        override fun engineLoad(stream: InputStream?, password: CharArray?) = Unit
    }

    companion object {
        val keys = mutableMapOf<String, SecretKey>()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class PairingSecretAndPinTest {
    @get:Rule val state = GuardStateRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val prefs = context.getSharedPreferences("omnimonitor_parent_child", Context.MODE_PRIVATE)
    private val secret = "JBSWY3DPEHPK3PXPJBSWY3DPEHPK3PXP"

    @After
    fun tearDown() {
        Security.removeProvider("AndroidKeyStore")
        FakeKeystoreProvider.keys.clear()
        AppDatabase.getInstance(context).close()
        AppDatabase::class.java.declaredFields.first { it.name == "INSTANCE" }.apply { isAccessible = true }.set(null, null)
    }

    private fun storedText() = prefs.all.values.joinToString()

    @Test
    fun newSecrets_areNeverStoredAsPlainText() {
        Security.addProvider(FakeKeystoreProvider())
        ParentCommandEngine.setPairedSecretBase32(context, secret)
        ParentCommandEngine.setPeerSecretBase32(context, "CHILD1", secret)
        assertFalse(storedText().contains(secret))
        assertEquals(secret, ParentCommandEngine.getPairedSecretBase32(context))
        assertEquals(secret, ParentCommandEngine.getPairedSecretForPeer(context, "CHILD1"))
    }

    @Test
    fun oldPlainSecrets_areWrappedOnTheFirstRead() {
        Security.addProvider(FakeKeystoreProvider())
        prefs.edit().putString("paired_secret_b32", secret).putString("peer_secret_CHILD1", secret).commit()
        assertEquals(secret, ParentCommandEngine.getPairedSecretBase32(context))
        assertEquals(secret, ParentCommandEngine.getPeerSecretBase32(context, "CHILD1"))
        assertFalse(storedText().contains(secret))
        assertEquals(secret, ParentCommandEngine.getPairedSecretBase32(context))
        assertEquals(secret, ParentCommandEngine.getPeerSecretBase32(context, "CHILD1"))
    }

    @Test
    fun withoutAKeystore_theNewestSecretStillWorks() {
        Security.addProvider(FakeKeystoreProvider())
        ParentCommandEngine.setPairedSecretBase32(context, "MFRGGZDFMZTWQ2LK")
        Security.removeProvider("AndroidKeyStore")
        ParentCommandEngine.setPairedSecretBase32(context, secret)
        assertEquals(secret, ParentCommandEngine.getPairedSecretBase32(context))
        // The Keystore works again: the older wrapped secret must not come back.
        Security.addProvider(FakeKeystoreProvider())
        assertEquals(secret, ParentCommandEngine.getPairedSecretBase32(context))
    }

    @Test
    fun removingAPeer_removesItsSecret() {
        Security.addProvider(FakeKeystoreProvider())
        ParentCommandEngine.setPeerSecretBase32(context, "CHILD1", secret)
        ParentCommandEngine.removePeerSecrets(context, "CHILD1")
        assertEquals(null, ParentCommandEngine.getPeerSecretBase32(context, "CHILD1"))
    }

    @Test
    fun newPin_worksRightAfterALockout() {
        ParentCommandEngine.setLocalParentPin(context, "1111")
        fun lockOut() = repeat(5) { ParentCommandEngine.verifyLocalParentPinWithGuard(context, "0000", 1_000L, 5_000L) }
        lockOut()
        assertFalse(ParentCommandEngine.verifyLocalParentPinWithGuard(context, "1111", 1_000L, 5_000L).authorized)
        ParentCommandEngine.setLocalParentPin(context, "2222")
        assertTrue(ParentCommandEngine.verifyLocalParentPinWithGuard(context, "2222", 1_000L, 5_000L).authorized)

        lockOut()
        ParentCommandEngine.clearLocalParentPin(context)
        assertEquals("No Quick PIN configured", ParentCommandEngine.verifyLocalParentPinWithGuard(context, "2222", 1_000L, 5_000L).message)
    }

    @Test
    fun requestsFromTwoChildrenOnOnePairing_areBothAcceptedOnce() = runBlocking {
        val now = 1_800_000_000_000L
        android.os.SystemClock.setCurrentTimeMillis(now)
        ParentCommandEngine.setPairedSecretBase32(context, secret)
        val dao = AppDatabase.getInstance(context).lockDao()
        fun request(sequence: Long, issued: Long) = ParentCommandEngine.signChildRequest(
            TotpEngine.decodeBase32(secret), ParentCommandEngine.getPairId(context), 15, "Break", sequence, issued
        ).toTokenString()
        suspend fun receive(token: String) = QrPairingAndCommandHandler.handleScannedPayload(context, dao, token, now, ownerAuthorized = false)

        val fromA = request(10L, now - 2_000L)
        val fromB = request(1L, now - 1_000L)
        assertTrue(receive(fromA) is QrFamilyOutcome.ChildRequestReceived)
        assertTrue(receive(fromB) is QrFamilyOutcome.ChildRequestReceived)
        assertTrue(receive(fromA) is QrFamilyOutcome.Rejected)
        assertTrue(receive(fromB) is QrFamilyOutcome.Rejected)
    }
}
