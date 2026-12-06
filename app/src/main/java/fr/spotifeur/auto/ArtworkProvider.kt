package fr.spotifeur.auto

import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Shader
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import androidx.core.content.ContextCompat
import fr.spotifeur.BuildConfig
import fr.spotifeur.R
import fr.spotifeur.data.NetworkMonitor
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/** Addresses of the artwork provider, the only covers Android Auto can read. */
object ArtworkUris {
    val authority: String get() = "${BuildConfig.APPLICATION_ID}.artwork"

    /** The provider's address for a cover's original address, or null when it cannot serve it. */
    fun of(image: String?, size: Int = ArtworkPolicy.NOW_PLAYING): Uri? {
        val source = ArtworkPolicy.source(fr.spotifeur.data.largestSpotifyImage(image)) ?: return null
        return uri(source, size)
    }

    fun resource(name: String, size: Int = ArtworkPolicy.BROWSE_MIN): Uri = uri(ArtworkSource.Resource(name), size)

    private fun uri(source: ArtworkSource, size: Int): Uri {
        val builder = Uri.Builder().scheme(ContentResolver.SCHEME_CONTENT).authority(authority)
        when (source) {
            is ArtworkSource.Web -> builder.appendPath("web").appendQueryParameter("u", source.url)
            is ArtworkSource.Album -> builder.appendPath("album").appendPath(source.albumId.toString())
            is ArtworkSource.Cover -> builder.appendPath("cover").appendPath(source.name)
            is ArtworkSource.Resource -> builder.appendPath("res").appendPath(source.name)
        }
        return builder.appendQueryParameter("s", size.toString()).build()
    }

    /** A drawable of the app, by its resource name, for tab and action icons. */
    fun drawable(context: Context, resId: Int): Uri = Uri.Builder().scheme(ContentResolver.SCHEME_ANDROID_RESOURCE)
        .authority(context.packageName).appendPath(context.resources.getResourceTypeName(resId))
        .appendPath(context.resources.getResourceEntryName(resId)).build()
}

/**
 * Square JPEG covers for Android Auto, which only reads content and resource addresses. Read only:
 * covers from the catalogue's image hosts (an allow list), the album art of device files and the
 * pictures of multi-service playlists. Nothing else is reachable, and no file path is ever taken from
 * the address. Covers are cached on the device; without a cover, a placeholder is served.
 */
class ArtworkProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun getType(uri: Uri): String = "image/jpeg"

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException("The artwork provider is read only")
        val context = context ?: throw FileNotFoundException()
        val source = ArtworkPolicy.request(uri.pathSegments, uri.getQueryParameter("u")) ?: throw FileNotFoundException("Unknown artwork")
        if (source.private && callingPackage !in readers(context)) throw SecurityException("Not readable by this caller")
        val size = ArtworkPolicy.size(uri.getQueryParameter("s")?.toIntOrNull())
        return ParcelFileDescriptor.open(ArtworkCache.file(context, source, size), ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? {
        ArtworkPolicy.request(uri.pathSegments, uri.getQueryParameter("u")) ?: return null
        val columns = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        return MatrixCursor(columns, 1).apply {
            addRow(columns.map { column -> when (column) { OpenableColumns.DISPLAY_NAME -> "artwork.jpg"; else -> null } })
        }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException("Read only")
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException("Read only")
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException("Read only")

    /** Who may read the covers of the user's own files: the app, Android Auto, the system UI and, in debug builds, Media Controller Test. */
    private fun readers(context: Context): Set<String?> = buildSet {
        add(context.packageName); add("com.google.android.projection.gearhead"); add("com.android.systemui")
        if (BuildConfig.DEBUG) add("com.example.android.mediacontroller")
    }
}

/** The covers on disk, and how they are made. Blocking: call it off the main thread. */
internal object ArtworkCache {
    private const val TIMEOUT_MS = 4_000L
    private const val MAX_BYTES = 128L * 1024 * 1024
    private val permits = Semaphore(4)
    private val background = Executors.newFixedThreadPool(2)
    @Volatile private var lastSweep = 0L
    private val client by lazy {
        OkHttpClient.Builder().callTimeout(TIMEOUT_MS, TimeUnit.MILLISECONDS)
            // Without network a cover comes from disk or not at all, at once rather than after a timeout.
            .addInterceptor { chain -> if (!NetworkMonitor.online.value) throw IOException("No connection"); chain.proceed(chain.request()) }
            .build()
    }

    fun file(context: Context, source: ArtworkSource, size: Int): File {
        val directory = File(context.noBackupFilesDir, "aa-art").apply { mkdirs() }
        val target = File(directory, ArtworkPolicy.cacheName(source, size))
        if (target.length() > 0) return target
        val made = if (permits.tryAcquire(TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
            try { target.length() > 0 || make(context, source, size, target) } finally { permits.release() }
        } else false
        if (made) sweep(directory)
        return if (made) target else placeholder(context, directory, size)
    }

    /** Fills the cache ahead of time, for the next tracks of the queue. */
    fun prefetch(context: Context, uri: Uri?) {
        if (uri == null || uri.authority != ArtworkUris.authority) return
        val source = ArtworkPolicy.request(uri.pathSegments, uri.getQueryParameter("u")) ?: return
        val size = ArtworkPolicy.size(uri.getQueryParameter("s")?.toIntOrNull())
        val app = context.applicationContext
        background.execute { runCatching { file(app, source, size) } }
    }

    private fun make(context: Context, source: ArtworkSource, size: Int, target: File): Boolean {
        val bitmap: Bitmap? = try {
            when (source) {
                is ArtworkSource.Web -> download(ArtworkPolicy.sized(source.url, size))?.let { decode(it, size) }
                is ArtworkSource.Album -> context.contentResolver.openInputStream(
                    ContentUris.withAppendedId(Uri.parse("content://media/external/audio/albumart"), source.albumId))?.use { decode(it.readBytes(), size) }
                is ArtworkSource.Cover -> File(File(context.filesDir, "playlist-covers"), source.name).takeIf(File::isFile)?.readBytes()?.let { decode(it, size) }
                is ArtworkSource.Resource -> card(context, size)
            }
        } catch (_: IOException) { null } catch (_: SecurityException) { null } catch (_: OutOfMemoryError) { null }
        if (bitmap == null) return false
        return write(frame(bitmap, size), target)
    }

    private fun download(url: String): ByteArray? = try {
        client.newCall(Request.Builder().url(url).build()).execute().use { response ->
            if (response.isSuccessful) response.body?.bytes() else null
        }
    } catch (_: IOException) { null } catch (_: IllegalArgumentException) { null }

    /** Decodes at no more than twice the output size, to keep memory small. */
    private fun decode(bytes: ByteArray, size: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (minOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= size) sample *= 2
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
    }

    /** Square, centred, without the dark bars of video thumbnails, at [size] pixels. */
    private fun frame(bitmap: Bitmap, size: Int): Bitmap {
        val rows = ArtworkPolicy.contentRows(bitmap.height) { row -> darkRow(bitmap, row) }
        val (left, top, side) = ArtworkPolicy.square(bitmap.width, rows)
        val output = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        Canvas(output).apply {
            drawColor(Color.BLACK)
            drawBitmap(bitmap, Rect(left, top, left + side, top + side), Rect(0, 0, size, size), Paint(Paint.FILTER_BITMAP_FLAG))
        }
        if (output !== bitmap) bitmap.recycle()
        return output
    }

    private fun darkRow(bitmap: Bitmap, row: Int): Boolean {
        val step = maxOf(1, bitmap.width / 32)
        var x = 0
        while (x < bitmap.width) {
            val pixel = bitmap.getPixel(x, row)
            if (Color.red(pixel) + Color.green(pixel) + Color.blue(pixel) > 3 * 24) return false
            x += step
        }
        return true
    }

    /** The liked songs card: a gradient with a white heart. */
    private fun card(context: Context, size: Int): Bitmap {
        val output = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        canvas.drawRect(0f, 0f, size.toFloat(), size.toFloat(), Paint().apply {
            shader = LinearGradient(0f, 0f, size.toFloat(), size.toFloat(), Color.rgb(69, 32, 160), Color.rgb(142, 140, 216), Shader.TileMode.CLAMP)
        })
        ContextCompat.getDrawable(context, R.drawable.ic_auto_heart)?.let { heart ->
            val inset = size * 3 / 10
            heart.setBounds(inset, inset, size - inset, size - inset)
            heart.draw(canvas)
        }
        return output
    }

    private fun placeholder(context: Context, directory: File, size: Int): File {
        val file = File(directory, "placeholder-$size.jpg")
        if (file.length() > 0) return file
        val output = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        canvas.drawColor(Color.rgb(40, 40, 46))
        ContextCompat.getDrawable(context, R.drawable.ic_auto_album)?.let { icon ->
            val inset = size * 3 / 10
            icon.setBounds(inset, inset, size - inset, size - inset)
            icon.alpha = 140
            icon.draw(canvas)
        }
        write(output, file)
        return file
    }

    private fun write(bitmap: Bitmap, target: File): Boolean {
        val temporary = File(target.parentFile, target.name + ".tmp-" + System.nanoTime())
        return try {
            temporary.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it) }
            temporary.renameTo(target) || run { temporary.delete(); target.length() > 0 }
        } catch (_: IOException) { temporary.delete(); false }
        finally { bitmap.recycle() }
    }

    /** Keeps the folder under [MAX_BYTES], oldest covers first; at most once a minute. */
    private fun sweep(directory: File) {
        val now = System.currentTimeMillis()
        if (now - lastSweep < 60_000) return
        lastSweep = now
        val files = directory.listFiles()?.filter { it.isFile && !it.name.startsWith("placeholder") } ?: return
        var total = files.sumOf(File::length)
        if (total <= MAX_BYTES) return
        for (file in files.sortedBy(File::lastModified)) {
            if (total <= MAX_BYTES * 3 / 4) break
            total -= file.length()
            file.delete()
        }
    }
}
