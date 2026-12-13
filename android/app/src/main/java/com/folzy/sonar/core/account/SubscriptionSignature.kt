package com.folzy.sonar.core.account

import java.math.BigInteger
import java.security.MessageDigest
import java.util.Base64

// Подпись блока `subscription` из `GET /me` (`server/sonar/subsign.py`, `docs/API.md` §1): Ed25519 над строкой
// `sonar-sub1|<id>|<deep>|<plan>|<until>|<via>|<limits>|<dev>|<iat>`. Проверка своя (BigInteger, RFC 8032): в JDK Ed25519
// есть только с API 33, а minSdk 26. **Строку и проверку менять во всех клиентах сразу**
// (iPhone `SubscriptionSignature.swift`, ПК `subscription-signature.ts`).
object SubscriptionSignature {
    /** Открытый ключ сервера, base64url, 32 байта (`GET /api/sub-key`). */
    const val PUBLIC_KEY = "RVmRbG_wvSS8GGvT10yveMW4EbXdYDZQE0xmj5BHtKI"

    private val TWO: BigInteger = BigInteger.valueOf(2)
    private val P = TWO.pow(255) - BigInteger.valueOf(19)
    private val Q = TWO.pow(252) + BigInteger("27742317777372353535851937790883648493")
    private val D = (BigInteger.valueOf(-121665) * inv(BigInteger.valueOf(121666))).mod(P)
    private val I = TWO.modPow((P - BigInteger.ONE) / BigInteger.valueOf(4), P)
    private val ZERO: BigInteger = BigInteger.ZERO
    private val ONE: BigInteger = BigInteger.ONE
    private val EIGHT = BigInteger.valueOf(8)

    private class Point(val x: BigInteger, val y: BigInteger, val z: BigInteger, val t: BigInteger)

    private fun inv(a: BigInteger): BigInteger = a.modPow(P - TWO, P)

    private fun add(a: Point, b: Point): Point {
        val aa = ((a.y - a.x) * (b.y - b.x)).mod(P)
        val bb = ((a.y + a.x) * (b.y + b.x)).mod(P)
        val cc = (TWO * a.t * b.t * D).mod(P)
        val dd = (TWO * a.z * b.z).mod(P)
        val e = bb - aa
        val f = dd - cc
        val g = dd + cc
        val h = bb + aa
        return Point((e * f).mod(P), (g * h).mod(P), (f * g).mod(P), (e * h).mod(P))
    }

    private fun mul(s: BigInteger, p: Point): Point {
        var q = Point(ZERO, ONE, ONE, ZERO)
        var a = p
        var e = s
        while (e.signum() > 0) {
            if (e.testBit(0)) q = add(q, a)
            a = add(a, a)
            e = e.shiftRight(1)
        }
        return q
    }

    private fun same(a: Point, b: Point): Boolean =
        (a.x * b.z - b.x * a.z).mod(P).signum() == 0 && (a.y * b.z - b.y * a.z).mod(P).signum() == 0

    private fun le(bytes: ByteArray): BigInteger = BigInteger(1, bytes.reversedArray())

    private fun recoverX(y: BigInteger, sign: Int): BigInteger? {
        if (y >= P) return null
        val y2 = y * y
        val x2 = ((y2 - ONE) * inv(D * y2 + ONE)).mod(P)
        var x = x2.modPow((P + BigInteger.valueOf(3)) / EIGHT, P)
        if ((x * x - x2).mod(P).signum() != 0) x = (x * I).mod(P)
        if ((x * x - x2).mod(P).signum() != 0) return null
        if (x.signum() == 0 && sign == 1) return null
        if ((if (x.testBit(0)) 1 else 0) != sign) x = P - x
        return x
    }

    private fun decode(bytes: ByteArray): Point? {
        if (bytes.size != 32) return null
        val raw = le(bytes)
        val sign = if (raw.testBit(255)) 1 else 0
        val y = raw.clearBit(255)
        val x = recoverX(y, sign) ?: return null
        return Point(x, y, ONE, (x * y).mod(P))
    }

    private val base: Point by lazy {
        val y = (BigInteger.valueOf(4) * inv(BigInteger.valueOf(5))).mod(P)
        val x = recoverX(y, 0)!!
        Point(x, y, ONE, (x * y).mod(P))
    }

    /** Ed25519 по RFC 8032: `[8][S]B == [8]R + [8][k]A`. */
    fun verify(publicKey: ByteArray, message: ByteArray, signature: ByteArray): Boolean {
        if (publicKey.size != 32 || signature.size != 64) return false
        val a = decode(publicKey) ?: return false
        val r = decode(signature.copyOfRange(0, 32)) ?: return false
        val s = le(signature.copyOfRange(32, 64))
        if (s >= Q) return false
        val digest = MessageDigest.getInstance("SHA-512").digest(signature.copyOfRange(0, 32) + publicKey + message)
        val k = le(digest).mod(Q)
        val left = mul(EIGHT, mul(s, base))
        val right = mul(EIGHT, add(r, mul(k, a)))
        return same(left, right)
    }

    private fun bytes(text: String): ByteArray? = runCatching { Base64.getUrlDecoder().decode(text) }.getOrNull()

    /** Строка, которую подписал сервер. */
    fun message(userId: String, sub: ServerSubscription): String {
        fun flag(v: Boolean?) = if (v == true) "1" else "0"
        return listOf(
            "sonar-sub1", userId, flag(sub.deep), sub.plan.orEmpty(), sub.until?.toString().orEmpty(), sub.via.orEmpty(),
            flag(sub.limits), flag(sub.dev), sub.iat?.toString().orEmpty(),
        ).joinToString("|")
    }

    /** Подпись верна: подписано сервером для этого человека, ни одно поле не менялось. */
    fun isValid(userId: String, sub: ServerSubscription, key: String = PUBLIC_KEY): Boolean {
        if (sub.iat == null) return false
        val sig = sub.sig?.let(::bytes) ?: return false
        val pub = bytes(key) ?: return false
        return verify(pub, message(userId, sub).toByteArray(Charsets.UTF_8), sig)
    }

    private class Checked(val input: String, val ok: Boolean)

    @Volatile private var last: Checked? = null

    /**
     * Подписка для решений приложения: с верной подписью — как пришла; нет подписи, чужая или правленая — «Deep нет,
     * пределы включены». Нет аккаунта — null (бесплатный, пределов нет). Результат последней проверки помнится:
     * `SonarDeep.mine` зовут часто, а блок меняется редко.
     */
    fun verified(user: AccountUser?, key: String = PUBLIC_KEY): ServerSubscription? {
        if (user == null) return null
        val sub = user.subscription
        val ok = if (sub == null) {
            false
        } else {
            val input = "$key|${user.id}|${message(user.id, sub)}|${sub.sig}"
            last?.takeIf { it.input == input }?.ok ?: isValid(user.id, sub, key).also { last = Checked(input, it) }
        }
        return if (ok) sub else ServerSubscription(deep = false, limits = true)
    }
}
