package tk.glucodata.ui.journal

import android.app.Application
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.ResponseFormat
import java.io.File
import java.net.URL
import java.security.MessageDigest
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import tk.glucodata.Log

private const val MODEL = "gemma-4-E2B-it.litertlm"
private const val REVISION = "c6a1202a829ddd234650c1adaebfa7215c935c8b"
private const val DIGEST = "3bbd6af6e175fec302cf1a0ebbbf13a0dd15a446215e20abec980042d9f27415"
private const val SIZE = 2481831936L
private const val SCHEMA = """{"type":"object","properties":{"vessel":{"type":"string"},"items":{"type":"array","maxItems":12,"items":{"type":"object","properties":{"name":{"type":"string"},"preparation":{"type":"string"},"grams":{"type":"integer"}},"required":["name","preparation","grams"]}}},"required":["vessel","items"]}"""

internal fun Context.mealModel() = File(noBackupFilesDir, "$REVISION-$MODEL")
internal fun Context.mealModelPart() = File(noBackupFilesDir, "$MODEL.part")

// Process death during the download leaves the .part file behind. The picker
// only checks the completed model, so reclaim the partial file when the
// feature is reopened instead of letting it occupy gigabytes invisibly.
internal fun Context.cleanAbandonedMealDownload() {
    if (!downloadLock.tryLock()) return
    try {
        mealModelPart().delete()
    } finally {
        downloadLock.unlock()
    }
}

internal fun supportsMealModel() = Build.VERSION.SDK_INT >= 28 && Process.is64Bit()

private val downloadLock = Mutex()

internal suspend fun Context.downloadMealModel(progress: (Float) -> Unit) = withContext(Dispatchers.IO) {
    downloadLock.withLock {
        if (!mealModel().exists()) fetchMealModel(progress)
    }
}

private suspend fun Context.fetchMealModel(progress: (Float) -> Unit) {
    // Reclaim any partial download left behind by process death before checking space.
    val tmp = mealModelPart()
    if (tmp.exists()) check(tmp.delete())
    check(supportsMealModel() && noBackupFilesDir.usableSpace > SIZE + 512_000_000L)
    val digest = MessageDigest.getInstance("SHA-256")
    val url = URL("https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/$REVISION/$MODEL")
    val connection = url.openConnection() as HttpsURLConnection
    try {
        connection.connectTimeout = 15000
        connection.readTimeout = 30000
        check(connection.responseCode == 200)
        connection.inputStream.use { input ->
            tmp.outputStream().use { out ->
                val buffer = ByteArray(128 * 1024)
                var total = 0L
                var last = 0L
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    check(total <= SIZE)
                    digest.update(buffer, 0, count)
                    out.write(buffer, 0, count)
                    if (total - last >= 8_000_000) {
                        last = total
                        withContext(Dispatchers.Main) { progress(total.toFloat() / SIZE) }
                    }
                }
                check(total == SIZE && digest.digest().joinToString("") { "%02x".format(it) } == DIGEST)
            }
        }
        currentCoroutineContext().ensureActive()
        check(tmp.renameTo(mealModel()))
    } finally {
        connection.disconnect()
        tmp.delete()
    }
}

internal class MealGpuTimeout : Exception()

private const val WARM_GPU = 1
private const val GEMMA_REQUEST = 2
private const val NANO_REQUEST = 3

// Keep both SDKs off the CGM process. Only Gemma clients request GPU warmup.
class MealInferenceService : Service() {
    private val worker = HandlerThread("MealInference")
    private var engine: Engine? = null
    private var nanoInitialized = false
    private lateinit var inbox: Messenger

    override fun onCreate() {
        super.onCreate()
        check(supportsMealModel() && Application.getProcessName() == "$packageName:ml")
        worker.start()
        inbox = Messenger(Handler(worker.looper) { request ->
            handle(request)
            true
        })
    }

    private fun handle(request: Message) {
        val response = Message.obtain(null, request.what)
        try {
            if (request.what == WARM_GPU) {
                if (engine == null) {
                    val config = EngineConfig(modelPath = mealModel().path, backend = Backend.GPU(),
                        visionBackend = Backend.GPU(), cacheDir = codeCacheDir.path, maxNumImages = 2, maxNumTokens = 4096)
                    engine = Engine(config).apply { initialize() }
                }
                response.data.putBoolean("ready", true)
                request.replyTo.send(response)
                return
            }
            val frames = (0..1).mapNotNull { request.data.getByteArray("frame$it") }
            val prompt = requireNotNull(request.data.getString("prompt"))
            if (request.what == NANO_REQUEST) {
                // Android content providers initialize ML Kit in the default process only.
                if (!nanoInitialized) {
                    com.google.mlkit.common.MlKit.initialize(applicationContext)
                    nanoInitialized = true
                }
                val bitmaps = frames.map { requireNotNull(BitmapFactory.decodeByteArray(it, 0, it.size)) }
                val result = runBlocking { nanoMeal(bitmaps, prompt, request.data.getBoolean("download")) }
                if (result == null) response.data.putBoolean("download", true)
                else response.data.putString("result", result.json())
            } else {
                check(request.what == GEMMA_REQUEST)
                val parts = frames.map { Content.ImageBytes(it) } + Content.Text(prompt)
                val config = ConversationConfig(enableResponseFormat = true, maxOutputToken = 768)
                val result = checkNotNull(engine).createConversation(config).use {
                    it.sendMessage(Contents.of(parts), responseFormat = ResponseFormat.json(SCHEMA))
                        .contents.contents.filterIsInstance<Content.Text>().single().text
                }
                if (result.length <= 8192) response.data.putString("result", result)
            }
        } catch (_: NanoUnavailable) {
            response.data.putBoolean("unavailable", true)
        } catch (failure: Throwable) {
            if (failure is VirtualMachineError || failure is ThreadDeath) throw failure
            // No SDK messages, prompts, photo contents or model replies in the trace.
            response.data.putString("failure", failure.javaClass.simpleName)
        }
        request.replyTo?.let { runCatching { it.send(response) } }
    }

    override fun onBind(intent: Intent): IBinder = inbox.binder

    override fun onDestroy() {
        super.onDestroy()
        // A native call can still be compiling or generating. Only this dedicated process may exit.
        if (Build.VERSION.SDK_INT >= 28 && Application.getProcessName() == "$packageName:ml") {
            Process.killProcess(Process.myPid())
        }
    }
}

internal class MealEngine(private val context: Context, private val gemma: Boolean = true) : ServiceConnection, AutoCloseable {
    private val service = CompletableDeferred<Messenger>()
    private var active: CompletableDeferred<android.os.Bundle>? = null
    private var bound = supportsMealModel() && try {
        context.bindService(Intent(context, MealInferenceService::class.java), this, Context.BIND_AUTO_CREATE)
    } catch (_: RuntimeException) {
        false
    }

    override fun onServiceConnected(name: ComponentName, binder: IBinder) {
        if (!bound) return
        val remote = Messenger(binder)
        try {
            if (!gemma) {
                service.complete(remote)
                return
            }
            val start = android.os.SystemClock.elapsedRealtime()
            Log.i("MealPhoto", "Gemma GPU initialization started")
            val warm = Message.obtain(null, WARM_GPU)
            warm.replyTo = Messenger(Handler(Looper.getMainLooper()) { response ->
                if (bound && response.data.getBoolean("ready")) {
                    Log.i("MealPhoto", "Gemma GPU ready in ${android.os.SystemClock.elapsedRealtime() - start} ms")
                    service.complete(remote)
                } else {
                    Log.w("MealPhoto", "Gemma GPU initialization failed: ${response.data.getString("failure")}")
                    service.completeExceptionally(IllegalStateException())
                }
                true
            })
            remote.send(warm)
        } catch (_: android.os.RemoteException) {
            onServiceDisconnected(name)
        }
    }

    override fun onServiceDisconnected(name: ComponentName) {
        tk.glucodata.Log.w("MealPhoto", "Inference service disconnected (Gemma=$gemma)")
        val failure = IllegalStateException()
        service.completeExceptionally(failure)
        active?.completeExceptionally(failure)
        close()
    }

    override fun onBindingDied(name: ComponentName) = onServiceDisconnected(name)
    override fun onNullBinding(name: ComponentName) = onServiceDisconnected(name)

    private suspend fun <T : Any> gpuStage(stage: String, limit: Long, action: suspend () -> T): T {
        return withTimeoutOrNull(limit) { action() } ?: run {
            Log.w("MealPhoto", "Gemma GPU $stage timed out after $limit ms")
            close()
            throw MealGpuTimeout()
        }
    }

    suspend fun run(frames: List<Bitmap>, prompt: String, download: Boolean = false): MealPlate? {
        if (!gemma && !bound) throw NanoUnavailable()
        check(bound && frames.size <= 2 && active == null)
        val reply = CompletableDeferred<android.os.Bundle>()
        active = reply
        try {
            val request = Message.obtain(null, if (gemma) GEMMA_REQUEST else NANO_REQUEST)
            request.data.putBoolean("download", download)
            request.data.putString("prompt", prompt)
            val bytes = withContext(Dispatchers.Default) { frames.map { it.mealJpeg() } }
            require(bytes.sumOf { it.size } <= 480_000)
            bytes.forEachIndexed { index, image -> request.data.putByteArray("frame$index", image) }
            request.replyTo = Messenger(Handler(Looper.getMainLooper()) {
                reply.complete(it.data)
                true
            })
            val data = if (gemma) {
                val remote = gpuStage("startup", 120_000L) { service.await() }
                Log.i("MealPhoto", "Gemma GPU generation started")
                remote.send(request)
                gpuStage("generation", 90_000L) { reply.await() }
            } else withTimeout(if (download) 600_000L else 90_000L) {
                service.await().send(request)
                reply.await()
            }
            if (data.getBoolean("unavailable")) throw NanoUnavailable()
            if (data.getBoolean("download")) return null
            data.getString("failure")?.let { tk.glucodata.Log.w("MealPhoto", "Inference failed (Gemma=$gemma): $it") }
            return readPlate(requireNotNull(data.getString("result")))
        } finally {
            active = null
        }
    }

    override fun close() {
        service.cancel()
        active?.cancel()
        if (bound) {
            bound = false
            context.unbindService(this)
        }
    }
}
