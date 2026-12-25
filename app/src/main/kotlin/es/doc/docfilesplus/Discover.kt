package es.doc.docfilesplus

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Busca en la red equipos con SMB o FTP. */
object Discover {
    class Found(val host: String, val name: String, val type: Server.Type)

    /** Bloquea unos segundos. Avisa de cada equipo según aparece. Devuelve false si no hay red local. */
    fun run(context: Context, found: (Found) -> Unit): Boolean {
        val mine = addresses(context)
        val hosts = mine.flatMap { me ->
            val b = me.address
            // Solo el tramo cercano: recorrer una red enorme tardaría demasiado.
            (1..254).map { InetAddress.getByAddress(byteArrayOf(b[0], b[1], b[2], it.toByte())) }.filter { it != me }
        }.distinct()
        val pool = Executors.newFixedThreadPool(64)
        for (host in hosts) {
            pool.execute {
                val types = Server.Type.network.filter { isOpen(host, it.port) }
                if (types.isEmpty()) return@execute
                val ip = host.hostAddress!!
                val name = netbios(host) ?: host.canonicalHostName.takeIf { it != ip }?.substringBefore('.') ?: ip
                types.forEach { found(Found(ip, name, it)) }
            }
        }
        pool.shutdown()
        pool.awaitTermination(40, TimeUnit.SECONDS)
        pool.shutdownNow()
        return hosts.isNotEmpty()
    }

    private fun addresses(context: Context): List<InetAddress> {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        @Suppress("DEPRECATION")
        return manager.allNetworks.filter { network ->
            val caps = manager.getNetworkCapabilities(network)
            caps != null && !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
        }.flatMap { manager.getLinkProperties(it)?.linkAddresses.orEmpty() }
            .map { it.address }.filter { it is Inet4Address && !it.isLoopbackAddress }
    }

    private fun isOpen(host: InetAddress, port: Int) = try {
        Socket().use { it.connect(InetSocketAddress(host, port), 700) }
        true
    } catch (e: IOException) {
        false
    }

    /** Nombre con el que Windows y muchos NAS se anuncian. */
    private fun netbios(host: InetAddress): String? = try {
        DatagramSocket().use { socket ->
            socket.soTimeout = 800
            val query = ByteArray(50)
            query[1] = 1
            query[5] = 1
            query[12] = 32
            // El nombre «*» en la codificación de NetBIOS: pide la lista de nombres del equipo.
            query[13] = 'C'.code.toByte()
            query[14] = 'K'.code.toByte()
            for (i in 15..44) query[i] = 'A'.code.toByte()
            query[47] = 0x21
            query[49] = 1
            socket.send(DatagramPacket(query, query.size, host, 137))
            val answer = DatagramPacket(ByteArray(1024), 1024)
            socket.receive(answer)
            val data = answer.data
            val count = data[56].toInt() and 0xff
            (0 until count).map { 57 + it * 18 }.filter { it + 18 <= answer.length }
                // Tipo 0 y sin la marca de grupo: el nombre del propio equipo.
                .firstOrNull { data[it + 15].toInt() == 0 && data[it + 16].toInt() and 0x80 == 0 }
                ?.let { String(data, it, 15, Charsets.ISO_8859_1).trim() }?.takeIf { it.isNotEmpty() }
        }
    } catch (e: IOException) {
        null
    }

    /** ¿Admite el servidor FTP pasar a una conexión cifrada? */
    fun offersTls(host: String, port: Int): Boolean = Socket().use { socket ->
        socket.connect(InetSocketAddress(host, port), 4000)
        socket.soTimeout = 8000
        val input = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1)
        fun reply(): String {
            while (true) {
                val line = input.readLine() ?: throw IOException("El servidor ha cerrado la conexión")
                // Las respuestas de varias líneas acaban en «220 », con espacio.
                if (line.length >= 3 && line.take(3).all(Char::isDigit) && line.getOrNull(3) != '-') return line
            }
        }
        reply()
        socket.getOutputStream().apply {
            write("AUTH TLS\r\n".toByteArray())
            flush()
        }
        reply().startsWith("234")
    }
}
