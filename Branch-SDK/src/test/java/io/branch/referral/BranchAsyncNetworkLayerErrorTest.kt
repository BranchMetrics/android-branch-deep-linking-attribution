package io.branch.referral

import android.Manifest
import android.net.NetworkCapabilities
import io.branch.referral.network.BranchAsyncNetworkLayer
import io.branch.referral.network.BranchRemoteInterface
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowNetworkCapabilities
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.MalformedURLException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownServiceException
import java.security.cert.CertificateException
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

class BranchAsyncNetworkLayerErrorTest : BranchTestBase() {

    private val context get() = RuntimeEnvironment.getApplication()

    private val apiUrl = "https://api3.branch.io/v2/event/standard"
    private val retryCount = 3
    private val allAttempts = 1 + retryCount

    private val attempts = AtomicInteger()
    private val lookups = AtomicInteger()
    private var publicAddress = InetAddress.getByAddress("api3.branch.io", byteArrayOf(18, 66, 1, 1))
    private var resolved: Array<InetAddress> = arrayOf(publicAddress)
    private var capabilities: NetworkCapabilities? = null

    @Before
    override fun setUpBase() {
        super.setUpBase()
        Branch.shutDown()
        Branch.initialize(
            context,
            BranchConfiguration.Builder("key_live_test123").setRetryCount(retryCount).setRetryInterval(1).build()
        )
    }

    @After
    override fun tearDownBase() {
        super.tearDownBase()
        Branch.shutDown()
    }

    private fun layer(openConnection: (URL) -> HttpsURLConnection): BranchAsyncNetworkLayer {
        return BranchAsyncNetworkLayer(
            Branch.getInstance(),
            CoroutineScope(SupervisorJob() + Dispatchers.IO),
            { url -> attempts.incrementAndGet(); openConnection(url) },
            { _ -> lookups.incrementAndGet(); resolved },
            { capabilities }
        )
    }

    private fun throwing(exception: Exception) = layer { throw exception }

    private fun responding(status: Int) = layer {
        val connection = mock(HttpsURLConnection::class.java)
        `when`(connection.responseCode).thenReturn(status)
        `when`(connection.outputStream).thenReturn(ByteArrayOutputStream())
        connection
    }

    private fun failureCode(layer: BranchAsyncNetworkLayer, url: String = apiUrl): Int {
        try {
            runBlocking { layer.doRestfulPost(url, JSONObject()) }
        } catch (e: BranchRemoteInterface.BranchRemoteException) {
            return e.branchErrorCode
        }
        fail("expected the request to fail")
        return 0
    }

    private fun grantNetworkState() {
        shadowOf(context).grantPermissions(Manifest.permission.ACCESS_NETWORK_STATE)
    }

    private fun onVpn() {
        val vpn = ShadowNetworkCapabilities.newInstance()
        shadowOf(vpn).addTransportType(NetworkCapabilities.TRANSPORT_VPN)
        capabilities = vpn
    }

    private fun assertFailure(expectedCode: Int, expectedAttempts: Int, layer: BranchAsyncNetworkLayer, url: String = apiUrl) {
        assertEquals("code", expectedCode, failureCode(layer, url))
        assertEquals("network attempts", expectedAttempts, attempts.get())
    }

    // -113: temporary, retried

    @Test
    fun sslException_isNoConnectivity_andRetried() {
        assertFailure(BranchError.ERR_BRANCH_NO_CONNECTIVITY, allAttempts, throwing(SSLException("Read error")))
    }

    @Test
    fun sslHandshakeException_isNoConnectivity_andRetried() {
        assertFailure(
            BranchError.ERR_BRANCH_NO_CONNECTIVITY, allAttempts,
            throwing(SSLHandshakeException("Remote host terminated the handshake"))
        )
    }

    @Test
    fun unexpectedEndOfStream_isNoConnectivity_andRetried() {
        assertFailure(
            BranchError.ERR_BRANCH_NO_CONNECTIVITY, allAttempts,
            throwing(IOException("unexpected end of stream on Connection{api3.branch.io:443}"))
        )
    }

    @Test
    fun socketReset_withoutVpnCheck_isNoConnectivity_andRetried() {
        onVpn()
        assertFailure(BranchError.ERR_BRANCH_NO_CONNECTIVITY, allAttempts, throwing(SocketException("Connection reset")))
    }

    @Test
    fun connectionRefused_onPublicAddressWithoutVpn_isNoConnectivity_andRetried() {
        grantNetworkState()
        capabilities = ShadowNetworkCapabilities.newInstance()
        assertFailure(BranchError.ERR_BRANCH_NO_CONNECTIVITY, allAttempts, throwing(ConnectException("Connection refused")))
    }

    // -122: known-permanent, still retried as today

    @Test
    fun malformedUrl_isOther_andRetried() {
        assertFailure(BranchError.ERR_OTHER, allAttempts, throwing(MalformedURLException("unknown protocol: foo")))
    }

    @Test
    fun invalidUrl_isOther() {
        assertEquals(BranchError.ERR_OTHER, failureCode(responding(200), "not a url"))
        assertEquals("no connection is opened for an invalid URL", 0, attempts.get())
    }

    @Test
    fun unknownService_isOther_andRetried() {
        assertFailure(BranchError.ERR_OTHER, allAttempts, throwing(UnknownServiceException("protocol doesn't support input")))
    }

    @Test
    fun peerUnverified_isOther_andRetried() {
        assertFailure(BranchError.ERR_OTHER, allAttempts, throwing(SSLPeerUnverifiedException("peer not authenticated")))
    }

    @Test
    fun handshakeCausedByCertificate_isOther_andRetried() {
        val handshake = SSLHandshakeException("Trust anchor for certification path not found")
        handshake.initCause(CertificateException("untrusted"))
        assertFailure(BranchError.ERR_OTHER, allAttempts, throwing(handshake))
    }

    // -123: DNS blocker, not retried

    @Test
    fun connectionRefused_whenHostResolvesToLocalAddress_isDnsBlocked_andNotRetried() {
        for (local in listOf(
            byteArrayOf(0, 0, 0, 0),
            ByteArray(16),
            byteArrayOf(127, 0, 0, 1),
            ByteArray(15) + byteArrayOf(1)
        )) {
            attempts.set(0)
            resolved = arrayOf(InetAddress.getByAddress("api3.branch.io", local))
            assertFailure(BranchError.ERR_BRANCH_DNS_BLOCKED, 1, throwing(ConnectException("Connection refused")))
        }
    }

    @Test
    fun ipLiteralHost_skipsTheDnsCheck() {
        resolved = arrayOf(InetAddress.getLoopbackAddress())
        assertFailure(
            BranchError.ERR_BRANCH_NO_CONNECTIVITY, allAttempts,
            throwing(ConnectException("Connection refused")), "https://127.0.0.1:8443/v1/test"
        )
        assertEquals("an IP literal is never looked up", 0, lookups.get())
    }

    // -124: VPN blocker, not retried

    @Test
    fun connectionRefused_onVpnWithPermission_isVpnBlocked_andNotRetried() {
        grantNetworkState()
        onVpn()
        assertFailure(BranchError.ERR_BRANCH_VPN_BLOCKED, 1, throwing(ConnectException("Connection refused")))
    }

    @Test
    fun connectionReset_onVpnWithPermission_isVpnBlocked_andNotRetried() {
        grantNetworkState()
        onVpn()
        assertFailure(BranchError.ERR_BRANCH_VPN_BLOCKED, 1, throwing(SocketException("Connection reset")))
    }

    @Test
    fun vpnWithoutPermission_isNoConnectivity_andRetried() {
        onVpn()
        assertFailure(BranchError.ERR_BRANCH_NO_CONNECTIVITY, allAttempts, throwing(ConnectException("Connection refused")))
    }

    @Test
    fun sslResetOnVpn_isNoConnectivity_andRetried() {
        grantNetworkState()
        onVpn()
        assertFailure(BranchError.ERR_BRANCH_NO_CONNECTIVITY, allAttempts, throwing(SSLException("Connection reset by peer")))
    }

    // Unchanged arms

    @Test
    fun socketTimeout_isTimedOut_andRetried() {
        assertFailure(BranchError.ERR_BRANCH_REQ_TIMED_OUT, allAttempts, throwing(SocketTimeoutException("timeout")))
    }

    // HTTP statuses

    @Test
    fun http408And429_returnTheStatus_afterOneAttempt() {
        for (status in listOf(408, 429)) {
            attempts.set(0)
            val response = runBlocking { responding(status).doRestfulPost(apiUrl, JSONObject()) }
            assertEquals(status, response.responseCode)
            assertEquals("status $status attempts", 1, attempts.get())
        }
    }

    @Test
    fun http5xx_isRetried() {
        val response = runBlocking { responding(503).doRestfulPost(apiUrl, JSONObject()) }
        assertEquals(503, response.responseCode)
        assertEquals(allAttempts, attempts.get())
    }
}
