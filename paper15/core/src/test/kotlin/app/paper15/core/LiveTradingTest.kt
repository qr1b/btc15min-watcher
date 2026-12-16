package app.paper15.core

import app.paper15.core.net.Ed25519
import app.paper15.core.net.Http
import app.paper15.core.net.KalshiEnv
import app.paper15.core.net.KalshiSigner
import app.paper15.core.net.KalshiTrading
import app.paper15.core.net.OrderAction
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.MGF1ParameterSpec
import java.security.spec.PSSParameterSpec
import java.util.Base64

class LiveTradingTest {
    private fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private fun pem(type: String, der: ByteArray) =
        "-----BEGIN $type-----\n" + Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(der) + "\n-----END $type-----\n"

    @Test fun `ed25519 matches the RFC 8032 test vector`() {
        val seed = hex("9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60")
        assertEquals("d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a", Ed25519.publicKey(seed).joinToString("") { "%02x".format(it) })
        val sig = Ed25519.sign(seed, ByteArray(0)).joinToString("") { "%02x".format(it) }
        assertEquals(
            "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e06522490155" +
                "5fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b",
            sig,
        )
    }

    @Test fun `ed25519 keys from a PEM sign what Java verifies`() {
        val kp = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val signer = KalshiSigner.from("key-1", pem("PRIVATE KEY", kp.private.encoded))
        assertEquals(KalshiSigner.Kind.ED25519, signer.kind)
        val sig = Base64.getDecoder().decode(signer.sign(1703123456789, "get", "/trade-api/v2/portfolio/balance?x=1"))
        val v = Signature.getInstance("Ed25519")
        v.initVerify(kp.public)
        v.update("1703123456789GET/trade-api/v2/portfolio/balance".toByteArray())
        assertTrue(v.verify(sig))
    }

    @Test fun `rsa keys in PKCS1 and PKCS8 sign RSA-PSS that verifies`() {
        val kp = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val pkcs8 = kp.private.encoded
        // PKCS#1 is the OCTET STRING inside PKCS#8: re-wrapping it must round-trip.
        val pkcs1 = pkcs8.copyOfRange(26, pkcs8.size)
        assertTrue(KalshiSigner.wrapPkcs1(pkcs1).contentEquals(pkcs8))
        KeyFactory.getInstance("RSA") // provider present
        for (p in listOf(pem("PRIVATE KEY", pkcs8), pem("RSA PRIVATE KEY", pkcs1))) {
            val signer = KalshiSigner.from("key-2", p)
            assertEquals(KalshiSigner.Kind.RSA, signer.kind)
            val sig = Base64.getDecoder().decode(signer.sign(42, "POST", "/trade-api/v2/portfolio/orders"))
            val v = Signature.getInstance("RSASSA-PSS")
            v.setParameter(PSSParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, 32, 1))
            v.initVerify(kp.public)
            v.update("42POST/trade-api/v2/portfolio/orders".toByteArray())
            assertTrue(v.verify(sig))
        }
    }

    @Test fun `bad keys are refused with a readable reason`() {
        val e = runCatching { KalshiSigner.from("id", "hello") }.exceptionOrNull()
        assertTrue(e is IllegalArgumentException)
    }

    // ---- Order client against a local fake of the Kalshi endpoints ----

    private var server: HttpServer? = null
    private val seen = ArrayList<Triple<String, String, String>>() // method, path, body
    private val headers = ArrayList<Map<String, String>>()

    private fun fake(routes: Map<String, String>): String {
        val s = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        s.createContext("/") { ex ->
            val body = ex.requestBody.readBytes().decodeToString()
            seen += Triple(ex.requestMethod, ex.requestURI.toString(), body)
            headers += ex.requestHeaders.mapValues { it.value.first() }
            val key = "${ex.requestMethod} ${ex.requestURI.path}"
            val out = (routes[key] ?: """{"error":{"code":"not_found","message":"no route $key"}}""").toByteArray()
            ex.sendResponseHeaders(if (routes.containsKey(key)) 200 else 404, out.size.toLong())
            ex.responseBody.use { it.write(out) }
        }
        s.start()
        server = s
        return "http://127.0.0.1:${s.address.port}/trade-api/v2"
    }

    @After fun stop() { server?.stop(0) }

    private fun client(base: String): KalshiTrading {
        val kp = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val signer = KalshiSigner.from("my-key", pem("PRIVATE KEY", kp.private.encoded))
        return TestTrading(base, signer)
    }

    /** Same client, pointed at the fake server. */
    private class TestTrading(base: String, signer: KalshiSigner) :
        KalshiTrading(Http(), KalshiEnv.DEMO, signer, { 1_700_000_000_000 }, base)

    @Test fun `a buy sends a signed IOC limit order and reads its fills`() = runBlocking {
        val base = fake(
            mapOf(
                "POST /trade-api/v2/portfolio/orders" to """{"order":{"order_id":"o1","client_order_id":"c1","status":"executed",
                    "fill_count_fp":"30.00","taker_fill_cost_dollars":"12.300000","maker_fill_cost_dollars":"0.000000",
                    "taker_fees_dollars":"0.510000","maker_fees_dollars":"0.000000"}}""",
                "GET /trade-api/v2/portfolio/fills" to """{"cursor":"","fills":[
                    {"order_id":"o1","count_fp":"20.00","yes_price_dollars":"0.4100","no_price_dollars":"0.5900","fee_cost":"0.3400"},
                    {"order_id":"o1","count_fp":"10.00","yes_price_dollars":"0.4000","no_price_dollars":"0.6000","fee_cost":"0.1700"}]}""",
            ),
        )
        val f = client(base).place("KXBTC15M-X", Side.UP, OrderAction.BUY, 40, 410, "c1")
        assertEquals(30, f.filled)
        assertEquals(122_000L, f.notionalCc) // 20 x 0.41 + 10 x 0.40 = $12.20
        assertEquals(5_100L, f.feeCc)
        assertEquals(407, f.avgPrice)

        val (method, path, body) = seen.first()
        assertEquals("POST", method)
        assertEquals("/trade-api/v2/portfolio/orders", path)
        val j = Json.parseToJsonElement(body).jsonObject
        assertEquals("yes", j["side"]!!.jsonPrimitive.content)
        assertEquals("buy", j["action"]!!.jsonPrimitive.content)
        assertEquals("0.4100", j["yes_price_dollars"]!!.jsonPrimitive.content)
        assertEquals("immediate_or_cancel", j["time_in_force"]!!.jsonPrimitive.content)
        assertEquals(null, j["reduce_only"])
        val h = headers.first()
        assertEquals("my-key", h["Kalshi-access-key"] ?: h["KALSHI-ACCESS-KEY"])
        assertEquals("1700000000000", h["Kalshi-access-timestamp"] ?: h["KALSHI-ACCESS-TIMESTAMP"])
    }

    @Test fun `a sell on Down is reduce-only at the No price`() = runBlocking {
        val base = fake(
            mapOf(
                "POST /trade-api/v2/portfolio/orders" to """{"order":{"order_id":"o2","client_order_id":"c2","status":"canceled",
                    "fill_count_fp":"0.00","taker_fees_dollars":"0.000000"}}""",
            ),
        )
        val f = client(base).place("KXBTC15M-X", Side.DOWN, OrderAction.SELL, 5, 595, "c2")
        assertEquals(0, f.filled)
        val j = Json.parseToJsonElement(seen.first().third).jsonObject
        assertEquals("no", j["side"]!!.jsonPrimitive.content)
        assertEquals("0.5950", j["no_price_dollars"]!!.jsonPrimitive.content)
        assertEquals("true", j["reduce_only"]!!.jsonPrimitive.content)
        assertEquals(1, seen.size) // nothing filled: no fills lookup
    }

    @Test fun `balance and errors`() = runBlocking {
        val base = fake(mapOf("GET /trade-api/v2/portfolio/balance" to """{"balance":12345,"balance_dollars":"123.45"}"""))
        val c = client(base)
        assertEquals(1_234_500L, c.balanceCc())
        val e = runCatching { c.findOrder("T", Side.UP, "zzz", 500) }.exceptionOrNull()
        assertTrue(e?.message.orEmpty().contains("no route"))
    }
}
