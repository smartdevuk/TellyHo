package app.tellyho.player

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OfflineArtworkTest {
    private lateinit var image: File
    private lateinit var video: File
    @Before fun files() {
        val directory = ApplicationProvider.getApplicationContext<Application>().filesDir
        image = File.createTempFile("offline-art-", ".jpg", directory).also { it.delete() }
        video = File(directory, image.nameWithoutExtension + ".ts")
    }
    @After fun removeOwnFiles() {
        image.delete()
        video.delete()
        File(image.parentFile, image.nameWithoutExtension + ".tmp").delete()
    }

    private fun withReply(reply: (OutputStream) -> Unit, check: (String) -> Unit) {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5000
            val task = FutureTask<Unit> {
                server.accept().use { socket ->
                    socket.soTimeout = 5000
                    val input = socket.getInputStream().bufferedReader()
                    while (!input.readLine().isNullOrBlank()) { }
                    reply(socket.getOutputStream())
                }
            }
            val responder = thread(isDaemon = true) { task.run() }
            try { check("http://127.0.0.1:${server.localPort}/private-user/private-poster.png"); task.get(5, TimeUnit.SECONDS) }
            finally { server.close(); responder.join(1000) }
        }
    }

    @Test fun aGuidePosterBecomesABoundedLocalJpegWithoutChangingTheVideo() {
        val bitmap = Bitmap.createBitmap(960, 540, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GREEN) }
        val content = ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        bitmap.recycle()
        val originalVideo = "unchanged local programme".toByteArray()
        video.writeBytes(originalVideo)
        withReply({ output ->
            output.write("HTTP/1.1 200 OK\r\nContent-Type: image/png\r\nContent-Length: ${content.size}\r\nConnection: close\r\n\r\n".toByteArray())
            output.write(content)
        }) { address ->
            assertTrue(OfflineArtwork.generate(video, image, address))
        }

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(image.absolutePath, bounds)
        assertEquals("image/jpeg", bounds.outMimeType)
        assertEquals(480, bounds.outWidth)
        assertEquals(270, bounds.outHeight)
        assertArrayEquals(originalVideo, video.readBytes())
        assertFalse(File(image.parentFile, image.nameWithoutExtension + ".tmp").exists())
    }

    @Test fun oversizedDeclaredArtworkIsRejectedBeforeReadingItsBody() {
        withReply({ output ->
            output.write("HTTP/1.1 200 OK\r\nContent-Type: image/png\r\nContent-Length: 2097153\r\nConnection: close\r\n\r\n".toByteArray())
        }) { address ->
            assertFalse(OfflineArtwork.generate(video, image, address))
        }
        assertFalse(image.exists())
        assertFalse(File(image.parentFile, image.nameWithoutExtension + ".tmp").exists())
    }

    @Test fun nonImageAndNonHttpArtworkFailWithoutCreatingAFile() {
        val content = "<html>private provider error</html>".toByteArray()
        withReply({ output ->
            output.write("HTTP/1.1 200 OK\r\nContent-Length: ${content.size}\r\nConnection: close\r\n\r\n".toByteArray())
            output.write(content)
        }) { address ->
            assertFalse(OfflineArtwork.generate(video, image, address))
        }
        assertFalse(OfflineArtwork.generate(video, image, "file:///private-provider-poster"))
        assertFalse(image.exists())
    }
}
