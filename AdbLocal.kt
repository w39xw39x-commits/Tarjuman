package com.tarjuman.tv

import android.content.Context
import android.util.Base64
import android.util.Log
import java.io.DataInputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.math.BigInteger
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher

/**
 * A tiny ADB client that talks to the receiver's OWN adbd over 127.0.0.1 (classic ADB over TCP).
 *
 * Why: the satellite tuner's sound never passes through Android, so a normal app cannot record it.
 * The shell user can (see [ShellCapture]). Connecting to the local adbd gives Tarjuman a shell.
 *
 * The first time, the TV asks "Allow USB debugging?" for Tarjuman's key: tick "Always allow".
 * Protocol: CNXN / AUTH (token signed with our RSA key, or our public key on first use) /
 * OPEN "exec:<cmd>" / WRTE + OKAY / CLSE. No external library.
 */
object AdbLocal {
    private const val TAG = "TJADB"
    private const val CNXN = 0x4e584e43
    private const val AUTH = 0x48545541
    private const val OPEN = 0x4e45504f
    private const val OKAY = 0x59414b4f
    private const val CLSE = 0x45534c43
    private const val WRTE = 0x45545257
    private const val VERSION = 0x01000000
    private const val MAX_DATA = 256 * 1024
    /** ports the receiver's classic adbd may listen on */
    val PORTS = intArrayOf(5556, 5555)

    internal class Msg(val cmd: Int, val a0: Int, val a1: Int, val data: ByteArray)

    class Conn internal constructor(private val sock: Socket) : AutoCloseable {
        private val inp = DataInputStream(sock.getInputStream().buffered(64 * 1024))
        private val out: OutputStream = sock.getOutputStream()

        internal fun send(cmd: Int, a0: Int, a1: Int, data: ByteArray = ByteArray(0)) {
            var sum = 0
            for (b in data) sum += (b.toInt() and 0xff)
            val h = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(cmd).putInt(a0).putInt(a1).putInt(data.size).putInt(sum).putInt(cmd xor -1)
            synchronized(out) { out.write(h.array()); if (data.isNotEmpty()) out.write(data); out.flush() }
        }

        internal fun recv(): Msg {
            val h = ByteArray(24); inp.readFully(h)
            val b = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN)
            val cmd = b.int; val a0 = b.int; val a1 = b.int; val len = b.int
            val data = ByteArray(len); if (len > 0) inp.readFully(data)
            return Msg(cmd, a0, a1, data)
        }

        internal fun timeout(ms: Int) { sock.soTimeout = ms }

        /**
         * Runs [command] with the shell user's rights and hands its raw stdout to [onData] until the
         * command ends, [keepGoing] turns false, or the connection drops.
         */
        fun exec(command: String, keepGoing: () -> Boolean, onData: (ByteArray, Int) -> Unit) {
            val local = 1
            send(OPEN, local, 0, "exec:$command\u0000".toByteArray())
            timeout(0)
            var remote = 0
            while (keepGoing()) {
                val m = recv()
                when (m.cmd) {
                    OKAY -> remote = m.a0
                    WRTE -> { onData(m.data, m.data.size); send(OKAY, local, m.a0) }
                    CLSE -> return
                }
            }
            if (remote != 0) try { send(CLSE, local, remote) } catch (_: Exception) { }
        }

        override fun close() { try { sock.close() } catch (_: Exception) { } }
    }

    /**
     * Runs one short shell command on its own connection and returns its whole output
     * (e.g. "screencap -p"), or null if the shell is not available. Never asks the user:
     * the key must already be trusted (it is once satellite sound has run).
     */
    fun run(c: Context, command: String, maxBytes: Int = 6 * 1024 * 1024): ByteArray? {
        if (available() == null) return null
        val conn = connect(c, onAskUser = {}, approveMs = 1500) ?: return null
        val out = java.io.ByteArrayOutputStream()
        return try {
            conn.exec(command, keepGoing = { out.size() < maxBytes }) { d, n -> out.write(d, 0, n) }
            out.toByteArray()
        } catch (e: Exception) {
            Log.w(TAG, "run \"${command.take(40)}\": ${e.message}"); null
        } finally { conn.close() }
    }

    // ------------------------------------------------------------------ key

    private fun keyPair(c: Context): KeyPair {
        val dir = File(c.filesDir, "adb").apply { mkdirs() }
        val priv = File(dir, "adbkey"); val pub = File(dir, "adbkey.pub")
        if (priv.exists() && pub.exists()) try {
            val kf = KeyFactory.getInstance("RSA")
            return KeyPair(kf.generatePublic(X509EncodedKeySpec(pub.readBytes())),
                kf.generatePrivate(PKCS8EncodedKeySpec(priv.readBytes())))
        } catch (e: Exception) { Log.w(TAG, "key reload", e) }
        val kp = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.genKeyPair()
        priv.writeBytes(kp.private.encoded); pub.writeBytes(kp.public.encoded)
        return kp
    }

    /** Public key in adbd's format (mincrypt RSAPublicKey, base64) + " name". */
    private fun adbPublicKey(pub: RSAPublicKey): ByteArray {
        val n = pub.modulus
        val words = 64
        val r32 = BigInteger.ONE.shiftLeft(32)
        val n0inv = r32.subtract(n.mod(r32).modInverse(r32)).toInt()
        val rr = BigInteger.ONE.shiftLeft(words * 32).modPow(BigInteger.valueOf(2), n)
        val b = ByteBuffer.allocate(4 + 4 + words * 4 + words * 4 + 4).order(ByteOrder.LITTLE_ENDIAN)
        b.putInt(words).putInt(n0inv)
        for (i in 0 until words) b.putInt(n.shiftRight(32 * i).toInt())
        for (i in 0 until words) b.putInt(rr.shiftRight(32 * i).toInt())
        b.putInt(pub.publicExponent.toInt())
        return (Base64.encodeToString(b.array(), Base64.NO_WRAP) + " tarjuman@tv\u0000").toByteArray()
    }

    private val SHA1_INFO = byteArrayOf(
        0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e, 0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14
    )

    /** adbd's token is signed as a SHA-1 digest with PKCS#1 v1.5 padding (raw RSA on our side). */
    private fun sign(kp: KeyPair, token: ByteArray): ByteArray {
        val k = 256
        val block = ByteArray(k)
        block[0] = 0; block[1] = 1
        val tail = SHA1_INFO.size + token.size
        for (i in 2 until k - tail - 1) block[i] = 0xff.toByte()
        block[k - tail - 1] = 0
        System.arraycopy(SHA1_INFO, 0, block, k - tail, SHA1_INFO.size)
        System.arraycopy(token, 0, block, k - token.size, token.size)
        return Cipher.getInstance("RSA/ECB/NoPadding").apply { init(Cipher.ENCRYPT_MODE, kp.private) }.doFinal(block)
    }

    // ------------------------------------------------------------------ connect

    /** Is any classic adbd port open on this device? (quick check, no handshake) */
    fun available(): Int? {
        for (p in PORTS) try {
            Socket().use { it.connect(InetSocketAddress("127.0.0.1", p), 600) }
            return p
        } catch (_: Exception) { }
        return null
    }

    /**
     * Connects and authenticates. [onAskUser] is called when the TV shows the
     * "Allow USB debugging?" prompt (first use): the user has up to [approveMs] to accept.
     */
    fun connect(c: Context, onAskUser: () -> Unit, approveMs: Int = 60000): Conn? {
        val port = available() ?: run { Log.i(TAG, "no classic adb port open"); return null }
        val kp = keyPair(c)
        val sock = Socket()
        return try {
            sock.connect(InetSocketAddress("127.0.0.1", port), 1500)
            sock.tcpNoDelay = true
            val conn = Conn(sock)
            conn.timeout(8000)
            conn.send(CNXN, VERSION, MAX_DATA, "host::\u0000".toByteArray())
            var signed = false; var offered = false
            while (true) {
                val m = conn.recv()
                when (m.cmd) {
                    CNXN -> { Log.i(TAG, "connected on $port: ${String(m.data).trim('\u0000')}"); return conn }
                    AUTH -> if (m.a0 == 1) {
                        if (!signed) {
                            signed = true
                            conn.send(AUTH, 2, 0, sign(kp, m.data))
                        } else if (!offered) {
                            // key not trusted yet: offer it, the TV asks the user
                            offered = true
                            conn.send(AUTH, 3, 0, adbPublicKey(kp.public as RSAPublicKey))
                            onAskUser()
                            conn.timeout(approveMs)
                        } else { Log.i(TAG, "key refused"); conn.close(); return null }
                    }
                    else -> Log.i(TAG, "unexpected 0x${Integer.toHexString(m.cmd)}")
                }
            }
            @Suppress("UNREACHABLE_CODE") null
        } catch (e: Exception) {
            Log.w(TAG, "connect on $port: ${e.javaClass.simpleName} ${e.message}")
            try { sock.close() } catch (_: Exception) { }
            null
        }
    }
}
